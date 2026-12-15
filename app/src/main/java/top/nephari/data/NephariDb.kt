package top.nephari.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * 会话持久化的库（Step 2 · 聊天软件骨架）
 *
 * ★ 为什么用系统 SQLite（android.database.sqlite）而不是 Room：
 *   依赖刻意保持最小（build.gradle 里就 4 个第三方），Room 要引 kapt/ksp + 一堆 androidx 包，
 *   编译机离线也要拉一堆东西 —— 骨架阶段不值得。
 *
 * ★ 消息表**预留了 tool_call / tool_result 的位置**（tool_calls / tool_call_id / tool_name / status）：
 *   这两列现在就有、现在就开始写，第 3 步「那道缝」才能直接长在消息模型上，不用重设计一遍。
 */
class NephariDb(ctx: Context) : SQLiteOpenHelper(ctx.applicationContext, NAME, null, VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE conversations(
              id          INTEGER PRIMARY KEY AUTOINCREMENT,
              title       TEXT    NOT NULL DEFAULT '',
              persona_id  INTEGER NOT NULL DEFAULT 0,   -- ★★ r202：会话绑人格（切人格 ⇒ 各聊各的）
              created_at  INTEGER NOT NULL,
              updated_at  INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE messages(
              id           INTEGER PRIMARY KEY AUTOINCREMENT,
              conv_id      INTEGER NOT NULL,
              seq          INTEGER NOT NULL,
              role         TEXT    NOT NULL,            -- system / user / assistant / tool
              content      TEXT    NOT NULL DEFAULT '',
              cmd          TEXT,                        -- tool：执行的命令原文（UI 还原工具卡）
              tool_calls   TEXT,                        -- assistant：tool_call 数组(JSON)
              tool_call_id TEXT,                        -- tool：回应哪个 tool_call
              tool_name    TEXT,                        -- tool：工具名（exec / sandbox.exec …）
              status       TEXT,                        -- ok / running / error（UI 回显用）
              reasoning    TEXT,                        -- ★ 乙-16：RikkaHub 导入带过来的思考段（★ 保真落地；UI 暂未展示）
              attachments  TEXT,                        -- ★ 乙-16：附件文件名列表(JSON)（图片/文档；文件落 filesDir/rikka/upload）
              created_at   INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_msg_conv ON messages(conv_id, seq)")
        createMemories(db)
        createUsage(db)
        // ★★ r202（乙-11）：人格 / 工作区 / 记忆留痕 三张新表
        createPersonas(db)
        createWorkspaces(db)
        createAudit(db)
        // ★★ r211（乙-20）：被共享方「从我这里移除」（只藏给自己）
        createHidden(db)
        // ★★ r232（乙-43 · A3）：收藏 / 文件夹（会话级组织 + 消息级收藏）
        createConvFolders(db)
        createFavorites(db)
        // ★★ r233（乙-44 · A2）：分支（同一 user 消息下挂多条 assistant ＋ 当前选中分支）
        createBranchActive(db)
        // ★★ r234（乙-45 · A5）：技能库（用户可保存、可复用的提示词/流程）
        createSkills(db)
        // ★★ r236（乙-47）：MCP 服务器（HTTP/SSE 型「远程」MCP；✗ 不做 stdio）
        createMcpServers(db)
        // ★★ r237（乙-48 · A6）：世界书（World Info / 设定集）—— 「本」+「条目」两张表
        createWorldBooks(db)
        createWorldEntries(db)
    }

    /**
     * ★★ r237（乙-48 · A6）：**世界书「本」表** —— 一组设定条目的容器（可多本）。
     *
     * · 挂载（★ 组合式：三者可叠加，任一命中即在本会话生效）：
     *     `mount_global=1` ⇒ 全局（所有会话）· `mount_personas` ⇒ 挂到这些人格 · `mount_convs` ⇒ 挂到这些会话
     *     存法：personas/convs 用逗号分隔的 id 串（小而稳，✗ 不再开第三张关联表 ⇒ 改动面最小）
     * · `enabled` = 本开关（关掉 ⇒ 整本不参与触发/注入）
     * · 随备份走（新增 `worldBooks` 键，加法式；条目随本一起走）
     */
    private fun createWorldBooks(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS worldbooks(
              id             INTEGER PRIMARY KEY AUTOINCREMENT,
              name           TEXT    NOT NULL DEFAULT '',   -- 名称
              description    TEXT    NOT NULL DEFAULT '',   -- 说明
              enabled        INTEGER NOT NULL DEFAULT 1,    -- 启用开关
              mount_global   INTEGER NOT NULL DEFAULT 0,    -- 挂全局（所有会话）
              mount_personas TEXT    NOT NULL DEFAULT '',   -- 挂指定人格（逗号分隔 id）
              mount_convs    TEXT    NOT NULL DEFAULT '',   -- 挂指定会话（逗号分隔 id）
              sort_index     INTEGER NOT NULL DEFAULT 0,    -- 排序位
              created_at     INTEGER NOT NULL,
              updated_at     INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    /**
     * ★★ r237（乙-48 · A6）：**世界书「条目」表** —— 一条静态设定（关键词命中才注入）。
     *
     * · `keywords` / `secondary_keywords` = 主 / 次关键词（逗号分隔）。
     *   ★ 触发口径：主关键词任一命中，且（若填了次关键词）次关键词至少一个也命中 ⇒ **AND**。
     * · `position` = `before`（系统提示前）/ `after`（系统提示后）—— 任务卡点名的两档
     * · `priority` = 优先级（**大者先注入**；同优先级按 id 稳定）
     * · `use_regex` / `case_sensitive` / `scan_depth` / `constant_active` = 高级项
     *   （默认大小写不敏感；正则需在 UI 明示；`constant_active=1` ⇒ 无需命中、常驻注入）
     */
    private fun createWorldEntries(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS world_entries(
              id                 INTEGER PRIMARY KEY AUTOINCREMENT,
              book_id            INTEGER NOT NULL,               -- 属于哪本
              name               TEXT    NOT NULL DEFAULT '',    -- 名称 / 备注
              keywords           TEXT    NOT NULL DEFAULT '',    -- 主关键词（逗号分隔）
              secondary_keywords TEXT    NOT NULL DEFAULT '',    -- 次关键词（逗号分隔；空 = 不要求）
              content            TEXT    NOT NULL DEFAULT '',    -- 内容（注入文本）
              position           TEXT    NOT NULL DEFAULT 'after', -- before / after（系统提示前 / 后）
              priority           INTEGER NOT NULL DEFAULT 100,   -- 优先级（大者先）
              enabled            INTEGER NOT NULL DEFAULT 1,     -- 启用开关
              use_regex          INTEGER NOT NULL DEFAULT 0,     -- 关键词按正则解释
              case_sensitive     INTEGER NOT NULL DEFAULT 0,     -- 大小写敏感（默认不敏感）
              scan_depth         INTEGER NOT NULL DEFAULT 4,     -- 扫描最近 N 条消息
              constant_active    INTEGER NOT NULL DEFAULT 0,     -- 常驻激活（无需命中）
              inject_depth       INTEGER NOT NULL DEFAULT 0,     -- ★ 对话中插入的深度（仅 position=depth）
              sort_index         INTEGER NOT NULL DEFAULT 0,     -- 排序位（按建序）
              created_at         INTEGER NOT NULL,
              updated_at         INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_world_entry_book ON world_entries(book_id)")
    }

    /**
     * ★★ r236（乙-47）：**MCP 服务器**表（外部 MCP 服务器 = 用户显式添加的远程 HTTP/SSE 端）。
     *
     * · `url` = MCP 端点（JSON-RPC over HTTP；也支持 2024-11-05 的 HTTP+SSE 传输）
     * · `auth_kind` / `auth_header`：认证方式 —— none / bearer / header（头名存这里）
     *   ★ **凭据本体（token）绝不进这张表** ⇒ 走 `SecretStore`（Keystore 保险柜），名 = `mcp_token_<id>`
     * · `tools_json` = 上次成功 `tools/list` 的缓存（**供离线/每轮声明**用 ⇒ 不在模型轮里发网络请求）
     * · `status` / `status_detail` = 最近一次连接结果（connected / failed ＋ 失败原文 ⇒ 状态可视、✗ 不静默）
     * · 一切落库（✗ 无内存态）⇒ 杀进程重启仍在 ✓；随备份走（新增 `mcpServers` 键，加法式；token 在加密 keys 信封里）
     */
    private fun createMcpServers(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS mcp_servers(
              id            INTEGER PRIMARY KEY AUTOINCREMENT,
              name          TEXT    NOT NULL DEFAULT '',   -- 名称
              url           TEXT    NOT NULL DEFAULT '',   -- 地址（URL）
              auth_kind     TEXT    NOT NULL DEFAULT 'none', -- none / bearer / header
              auth_header   TEXT    NOT NULL DEFAULT '',   -- auth_kind=header 时的头名
              note          TEXT    NOT NULL DEFAULT '',   -- 备注
              enabled       INTEGER NOT NULL DEFAULT 1,    -- 启用开关
              transport     TEXT    NOT NULL DEFAULT 'auto', -- auto / streamable / sse
              tools_json    TEXT    NOT NULL DEFAULT '',   -- tools/list 缓存（JSON 数组）
              status        TEXT    NOT NULL DEFAULT 'idle', -- idle / connected / failed
              status_detail TEXT    NOT NULL DEFAULT '',
              last_ok_at    INTEGER NOT NULL DEFAULT 0,
              created_at    INTEGER NOT NULL,
              updated_at    INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mcp_enabled ON mcp_servers(enabled)")
    }

    /**
     * ★★ r234（乙-45 · A5）：**技能库**表 —— 用户可保存、可复用的「提示词/流程」。
     *
     * · 一键套用口径 = **把正文插进输入框**（✗ 不改引擎、✗ 不注入系统提示）⇒ 用户可见、可改、可撤
     * · `extra` = 可选「附加参数」：套用时**追加在正文后**（一行，供补一句/填占位说明）
     * · `sort_index` = 手动排序位（列表上/下移交换 sort_index）
     * · 全部落库（✗ 无内存态）⇒ 杀进程重启仍在 ✓；随备份走（新增 `skills` 键，加法式）
     */
    private fun createSkills(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS skills(
              id          INTEGER PRIMARY KEY AUTOINCREMENT,
              name        TEXT    NOT NULL DEFAULT '',   -- 名称
              icon        TEXT    NOT NULL DEFAULT '',   -- 图标 / emoji
              description TEXT    NOT NULL DEFAULT '',   -- 描述（一句话）
              body        TEXT    NOT NULL DEFAULT '',   -- ★ 正文（提示词）
              extra       TEXT    NOT NULL DEFAULT '',   -- 可选：附加参数（套用时追加在正文后）
              sort_index  INTEGER NOT NULL DEFAULT 0,    -- 排序位（默认 = 建序）
              dir_name    TEXT    NOT NULL DEFAULT '',   -- ★★ r293：**目录版**落点 —— <filesDir>/skills/<dir_name>/SKILL.md（空 = 尚未物化，迁移时就地生成）
              created_at  INTEGER NOT NULL,
              updated_at  INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_skill_sort ON skills(sort_index)")
    }

    /**
     * ★★ r233（乙-44 · A2）：**分支选中态**表（轻量分支模型 ②）。
     *
     * ★ 口径：分支本身**不另立表** —— 「同一 user 消息下挂多条 assistant」由 `messages` 上两列表达：
     *   · `parent_id` = 这条回应消息（assistant/tool/…）回答的是哪条 user 消息（user 行恒 0）
     *   · `branch`    = 该 parent 下的**第几号分支**（0 = 原始回答；重发/编辑重跑 ⇒ 1,2,3…）
     *   本表只记**每条 user 消息当前选中哪一号分支**（UNIQUE(conv_id,user_mid) ⇒ 幂等）。
     * ⇒ 好处：改列 + 一表，改动小；✗ 不重建 messages、✗ 不动老行（老行 parent_id=0/branch=0 ⇒ 默认即原始分支）。
     */
    private fun createBranchActive(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS branch_active(
              id          INTEGER PRIMARY KEY AUTOINCREMENT,
              conv_id     INTEGER NOT NULL,
              user_mid    INTEGER NOT NULL,               -- 哪条 user 消息（messages.id）
              branch      INTEGER NOT NULL DEFAULT 0,     -- 当前选中分支号（0 = 原始回答）
              updated_at  INTEGER NOT NULL,
              UNIQUE(conv_id, user_mid)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_branch_conv ON branch_active(conv_id)")
    }

    /**
     * ★★ r232（乙-43）：会话文件夹表。
     *
     * 说明：外部的 `conversation_folder` 是 TEXT 主键 + `assistant_id`（按人格分文件夹）；
     * 我们**不需要按人格分**（会话本身已绑人格 `persona_id` ⇒ 列表已按人格过滤 ✓）⇒ 用自增整数主键，更简单。
     * `sort_index` 保留（将来手动排序用；现在按建序）。
     */
    private fun createConvFolders(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS conv_folders(
              id          INTEGER PRIMARY KEY AUTOINCREMENT,
              name        TEXT    NOT NULL DEFAULT '',
              sort_index  INTEGER NOT NULL DEFAULT 0,
              created_at  INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    /**
     * ★★ 2026-12-05：**会话小结表**（一条会话一行）。
     *
     * 为什么不是“再加一张消息级表”：小结是**会话的属性**（“这一场聊成了什么”），
     * 一条就够了，重写就覆盖（幂等）。检索时它比正文准得多，是「整理」这一层的产物。
     *   · `summary` 人/模型可读的一页纸；
     *   · `keywords` 留给检索（模型提炼的词，允许为空）；
     *   · `updated_at` 重写时盖新。
     */
    private fun createConvNotes(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS conv_notes(
              conv_id     INTEGER PRIMARY KEY,
              updated_at  INTEGER NOT NULL DEFAULT 0,
              summary     TEXT    NOT NULL DEFAULT '',
              keywords    TEXT    NOT NULL DEFAULT '',
              -- ★★ 2026-12-05：整理到哪条消息（`messages.seq`）—— 失败不推进，下次重试
              last_seq    INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    /**
     * ★★ r232（乙-43）：消息级收藏表。
     *
     * ★ 为什么存**快照**（seq / role / excerpt）：
     *   收藏页要能**独立渲染**（哪怕原消息之后被删/压缩）⇒ 不能只存 msg_id 去 join；
     *   同时存 conv_id + msg_id ⇒ 判据④「跳回原会话并定位到那条」能按 msg_id 精确定位 ✓。
     * ★ `UNIQUE(conv_id, msg_id)`：同一条消息重复收藏幂等（✗ 不出现两条）。
     */
    private fun createFavorites(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS favorites(
              id          INTEGER PRIMARY KEY AUTOINCREMENT,
              conv_id     INTEGER NOT NULL,
              msg_id      INTEGER NOT NULL,
              seq         INTEGER NOT NULL DEFAULT 0,
              role        TEXT    NOT NULL DEFAULT '',
              excerpt     TEXT    NOT NULL DEFAULT '',
              created_at  INTEGER NOT NULL,
              UNIQUE(conv_id, msg_id)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_fav_conv ON favorites(conv_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_fav_created ON favorites(created_at DESC)")
    }

    /** ★★ r202：人格表 —— 「记忆 + 提示词 + 工作区 + 会话」的容器（模型是里面可换的零件） */
    private fun createPersonas(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS personas(
              id            INTEGER PRIMARY KEY AUTOINCREMENT,
              name          TEXT    NOT NULL DEFAULT '',
              avatar        TEXT    NOT NULL DEFAULT '',
              system_prompt TEXT    NOT NULL DEFAULT '',   -- 空 = 用内置提示词
              workspace_id  INTEGER NOT NULL DEFAULT 0,
              model_ref     TEXT    NOT NULL DEFAULT '',   -- 空 = 跟全局主模型；★ 切模型不换人格
              tags          TEXT    NOT NULL DEFAULT '',   -- ★ 乙-16：RikkaHub assistant.tags（标签 id 列表）
              extras        TEXT    NOT NULL DEFAULT '',   -- ★ 乙-16：RikkaHub assistant 原始 JSON（★ 全字段保真；temperature/topP/maxTokens 与 regexes 已由 PersonaStore.paramsOf / regexesOf 消费，其余仅存档）
              enabled_skills TEXT   NOT NULL DEFAULT '',   -- ★★ r293：该人格**启用的技能目录名**（JSON 数组；★ 空 = 一个都不启用 ⇒ 默认关）
              created_at    INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    /** ★★ r202：工作区表 —— 共享只读底座（rootfs）+ 自己的可写工作目录（root_dir） */
    private fun createWorkspaces(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS workspaces(
              id          INTEGER PRIMARY KEY AUTOINCREMENT,
              name        TEXT    NOT NULL DEFAULT '',
              root_dir    TEXT    NOT NULL DEFAULT '',     -- ★ 自己的可写目录（✗ 不是底座副本）
              sandbox_on  INTEGER NOT NULL DEFAULT 1,
              shared      INTEGER NOT NULL DEFAULT 0,      -- ★ 手动共用标记
              write_dirs  TEXT    NOT NULL DEFAULT '',     -- ★★ r241（乙-52 · A11）：可写目录白名单（JSON 数组；空 = 只用自己的 root_dir）
              created_at  INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    /** ★★ r202：记忆留痕（共享 / 取消共享 / 编辑源 ⇒ 记一笔） */
    private fun createAudit(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memory_audit(
              id       INTEGER PRIMARY KEY AUTOINCREMENT,
              at       INTEGER NOT NULL,
              actor    INTEGER NOT NULL DEFAULT 0,     -- 谁干的（人格 id）
              action   TEXT    NOT NULL DEFAULT '',    -- share / unshare / edit_source
              mem_id   INTEGER NOT NULL DEFAULT 0,     -- 哪条记忆
              targets  TEXT    NOT NULL DEFAULT '',    -- 给了谁（人格 id 列表 / global）
              note     TEXT    NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_audit_at ON memory_audit(at DESC)")
    }

    /**
     * ★★ r211（乙-20）：「从我这里移除」表 —— **被共享方只藏给自己**。
     *
     * 依据 内部设计文档 §3.1：被共享方可「从我这里移除」——
     *   ✗ 不动源（`memories` 一个字不改）· ✗ 不改 owner · ✗ 不影响其他被共享者。
     * ※ 所以**不能**改 `memories.scope`（那是共享范围，改了会影响别人）⇒ 单开一张 (mem_id, persona) 表。
     * ※ UNIQUE(mem_id, persona)：同一条对同一人格只藏一行（重复 hide 幂等）。
     */
    private fun createHidden(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memory_hidden(
              id       INTEGER PRIMARY KEY AUTOINCREMENT,
              mem_id   INTEGER NOT NULL,               -- 哪条记忆（源仍在 memories 里）
              persona  INTEGER NOT NULL,               -- 谁把它藏了（被共享方）
              at       INTEGER NOT NULL,               -- 何时藏的
              UNIQUE(mem_id, persona)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_hidden_persona ON memory_hidden(persona)")
    }

    /**
     * ★ usage 记账表（2026-09-25 · B1/B2 第一步）
     *
     * 为什么落库：原来只 `Log.i("NephosUsage")` ⇒ 会话一停就没了 ⇒
     * 「本轮新增(全价)」这个**唯一该看的指标**没法跨会话比 ✗（`58` §三① 定的口径）
     * ⇒ 落库才能当「缓存指标的唯一度量工具」（`00-先读我`）
     */
    private fun createUsage(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS usage_log(
              id          INTEGER PRIMARY KEY AUTOINCREMENT,
              conv_id     INTEGER NOT NULL DEFAULT 0,
              call_no     INTEGER NOT NULL DEFAULT 0,   -- 本轮第几次调用（1=跳轮缓存，2+=轮内缓存）
              prompt      INTEGER NOT NULL DEFAULT 0,   -- 输入
              cached      INTEGER NOT NULL DEFAULT 0,   -- 命中缓存
              miss        INTEGER NOT NULL DEFAULT 0,   -- ★ 全价（= 本轮新增）
              completion  INTEGER NOT NULL DEFAULT 0,   -- 输出
              model       TEXT,
              created_at  INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_usage_time ON usage_log(created_at DESC)")
    }

    /** 记忆表（v2）—— 对应未完成总览 B 组（P0） */
    private fun createMemories(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS memories(
              id          INTEGER PRIMARY KEY AUTOINCREMENT,
              content     TEXT    NOT NULL,
              source      TEXT    NOT NULL DEFAULT 'model',  -- 谁写的：model / user / dreaming
              tags        TEXT    NOT NULL DEFAULT '',
              hits        INTEGER NOT NULL DEFAULT 0,        -- 被检索命中次数（给衰减/自升用）
              importance  REAL    NOT NULL DEFAULT 0.5,      -- ★ 不信模型自评：固定 0.5 起步
              layer       TEXT    NOT NULL DEFAULT 'external', -- ★ 分区：main=常驻注入 / external=不进上下文
              archived    INTEGER NOT NULL DEFAULT 0,        -- ★ 1 = 已归档（不进检索/注入，只留档）
              embedding   BLOB,                              -- 向量（与内容同一行 ⇒ 天然一致）
              embedding_model TEXT,                          -- ★ 这条向量是哪个模型算的（44/45 号）
              embedding_dim   INTEGER,                       -- ★ 维度（不匹配就不参与相似度）
              created_at  INTEGER NOT NULL,
              updated_at  INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mem_updated ON memories(updated_at DESC)")
    }

    /**
     * ★★ 幂等“确保列存在”——**不靠版本号**。
     *
     * 教训（2026-09-24 神农实测）：`onUpgrade` 里的 ALTER 被 `runCatching` 吞了，
     * 而 `user_version` 照样涨 ⇒ 库看起来是 v5、实际没有那两列 ⇒
     * 启动时 `no such column: embedding_model` ⇒ **向量整条链静默挂掉**。
     * ⇒ 所以改成每次开库都校验（**能就地修好旧库**）。
     */
    private fun ensureColumns(db: SQLiteDatabase, table: String, cols: List<Pair<String, String>>) {
        val have = HashSet<String>()
        runCatching {
            db.rawQuery("PRAGMA table_info($table)", null).use { c ->
                while (c.moveToNext()) have.add(c.getString(1))
            }
        }
        for ((name, type) in cols) {
            if (name in have) continue
            runCatching { db.execSQL("ALTER TABLE $table ADD COLUMN $name $type") }
                .onSuccess { android.util.Log.i("NephariDb", "补列 ✓ $table.$name") }
                .onFailure { android.util.Log.e("NephariDb", "补列失败 $table.$name", it) }
        }
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        // ★ 同一条教条：表也要“幂等地确保存在”，不靠版本号（老库直接修好）
        runCatching { createUsage(db) }
        runCatching { createPersonas(db) }
        runCatching { createWorkspaces(db) }
        runCatching { createAudit(db) }
        runCatching { createHidden(db) }
        // ★★ r232（乙-43）：收藏 / 文件夹两表的幂等确保（老库直接补上）
        runCatching { createConvFolders(db) }
        runCatching { createFavorites(db) }
        // ★★ r233（乙-44 · A2）：分支选中态表的幂等确保（老库直接补上）
        runCatching { createBranchActive(db) }
        // ★★ r234（乙-45 · A5）：技能库表的幂等确保（老库直接补上）
        runCatching { createSkills(db) }
        // ★★ r236（乙-47）：MCP 服务器表的幂等确保（老库直接补上）
        runCatching { createMcpServers(db) }
        // ★★ r237（乙-48 · A6）：世界书两表的幂等确保（老库直接补上）
        runCatching { createWorldBooks(db) }
        runCatching { createWorldEntries(db) }
        // ★★ 2026-12-05：会话小结表（「SESSION 记忆」的整理层）—— 新表、幂等建，✗ 不动老表
        runCatching { createConvNotes(db) }
        // ★★ r318：ChatGPT 套餐线的**原始 response items**（reasoning/tool 多轮要原样塞回去）
        //   ▪ 只加列、不删数据；老库开一次就自动补上
        //   ▪ 只有套餐线会写；其它连接这一列恒为 null（行为不变）
        ensureColumns(db, "messages", listOf("response_items" to "TEXT"))
        ensureColumns(
            db, "memories",
            listOf(
                "layer" to "TEXT NOT NULL DEFAULT 'external'",
                "archived" to "INTEGER NOT NULL DEFAULT 0",
                "embedding" to "BLOB",
                "embedding_model" to "TEXT",
                "embedding_dim" to "INTEGER",
                // ★★ r202：单条级 scope —— owner（归属人格）+ scope（private / share:<ids> / global）
                "owner" to "INTEGER NOT NULL DEFAULT 0",
                "scope" to "TEXT NOT NULL DEFAULT 'private'",
                // ★★ 2026-10-17（作者回执四①）：每条记忆一行短标题（关键词那一路也多一个命中面）
                "title" to "TEXT NOT NULL DEFAULT ''",
            )
        )
        // ★★ r202：老会话补 persona_id（归户在 PersonaStore.migrate 里做）
        // ★★ r232（乙-43）：会话级组织三列 —— ★ 全部 NOT NULL DEFAULT ⇒ 老行自动取默认值（0 = 未置顶/未归档/未分组）
        //   ⇒ ✗ 不丢任何会话；✗ 不改已有列；走的就是本文件那条「幂等补列、不靠版本号」的教条
        ensureColumns(
            db, "conversations",
            listOf(
                "persona_id" to "INTEGER NOT NULL DEFAULT 0",
                "pinned" to "INTEGER NOT NULL DEFAULT 0",
                "archived" to "INTEGER NOT NULL DEFAULT 0",
                "folder_id" to "INTEGER NOT NULL DEFAULT 0",
                // ★★ r274（P2 · 标未读）：1 = 未读。★ NOT NULL DEFAULT 0 ⇒ 老行自动取「已读」（✗ 不丢任何会话）
                "unread" to "INTEGER NOT NULL DEFAULT 0",
                // ★★ 2026-12-05：会话标签（逗号分隔）—— 会话检索的一个入口（与人格 tags 同形）
                "tags" to "TEXT NOT NULL DEFAULT ''",
                // ★★ 2026-12-05：**会话自己的 system 提示词**（非空 ⇒ 覆盖人格与内置；空 = 不覆盖）
                "system_prompt" to "TEXT NOT NULL DEFAULT ''",
            )
        )
        // ★★ 乙-16（r207）：外部包导入落点 —— 同样走「幂等补列」，老库自愈
        // ★★ r233（乙-44 · A2）：分支两列 —— ★ NOT NULL DEFAULT ⇒ 老行自动取「原始分支」（parent_id=0/branch=0）
        ensureColumns(db, "messages", listOf(
            "reasoning" to "TEXT", "attachments" to "TEXT",
            "parent_id" to "INTEGER NOT NULL DEFAULT 0", "branch" to "INTEGER NOT NULL DEFAULT 0",
        ))
        ensureColumns(db, "personas", listOf(
            "tags" to "TEXT NOT NULL DEFAULT ''",
            "extras" to "TEXT NOT NULL DEFAULT ''",
            // ★★ r293：按人格启用技能 —— 幂等补列（老库自愈），空 = 默认关
            "enabled_skills" to "TEXT NOT NULL DEFAULT ''",
        ))
        // ★★ r293：技能目录版 —— skills 补 dir_name（幂等补列，老库自愈；空 = 迁移时就地物化 SKILL.md）
        ensureColumns(db, "skills", listOf("dir_name" to "TEXT NOT NULL DEFAULT ''"))
        // ★★ r241（乙-52 · A11）：工作区「可写目录白名单」—— ★ 同一条教条：幂等补列、老库自愈
        //   ★ 空 = 只用它自己的 root_dir（**最小权限默认** ✗ 不是全开）
        ensureColumns(db, "workspaces", listOf("write_dirs" to "TEXT NOT NULL DEFAULT ''"))
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 → v2：加记忆表（保留原数据，不做破坏性升级）
        if (oldVersion < 2) createMemories(db)
        // v2 → v3：记忆加「分区 / 归档」两列（同模：ALTER TABLE，保留数据）
        if (oldVersion in 2 until 3) {
            runCatching { db.execSQL("ALTER TABLE memories ADD COLUMN layer TEXT NOT NULL DEFAULT 'external'") }
            runCatching { db.execSQL("ALTER TABLE memories ADD COLUMN archived INTEGER NOT NULL DEFAULT 0") }
        }
        // v3 → v4：记忆加向量列（★ 向量与内容**同一行** ⇒ 改内容必改向量，天然一致，
        //   不存在“索引与内容不一致”那个坑 —— 评审 40 §二）
        if (oldVersion in 3 until 4) {
            runCatching { db.execSQL("ALTER TABLE memories ADD COLUMN embedding BLOB") }
        }
        // v4 → v5：向量旁再加两列（评审 43 §三「第四件」）：
        //   ★ 不同模型算出的向量不能混比（**不报错**，只会给出一个“看着正常但无意义”的分数）
        //   ⇒ 得能识别“这条是旧模型算的” ⇒ 旧的那批不静默参与相似度
        if (oldVersion in 4 until 5) {
            runCatching { db.execSQL("ALTER TABLE memories ADD COLUMN embedding_model TEXT") }
            runCatching { db.execSQL("ALTER TABLE memories ADD COLUMN embedding_dim INTEGER") }
        }
        // v5 → v6（r232 · 乙-43）：会话级组织（置顶/归档/文件夹）+ 消息级收藏。
        //   ★ 同一条教条：ALTER 加列（NOT NULL DEFAULT ⇒ 老行安全取默认）+ 建新表，**✗ 不动老数据、✗ 不重建表**。
        //   （即便这里的 ALTER 被吞了，onOpen 的 ensureColumns 也会在下次开库时补上 ⇒ 双保险）
        if (oldVersion < 6) {
            runCatching { db.execSQL("ALTER TABLE conversations ADD COLUMN pinned INTEGER NOT NULL DEFAULT 0") }
            runCatching { db.execSQL("ALTER TABLE conversations ADD COLUMN archived INTEGER NOT NULL DEFAULT 0") }
            runCatching { db.execSQL("ALTER TABLE conversations ADD COLUMN folder_id INTEGER NOT NULL DEFAULT 0") }
            runCatching { createConvFolders(db) }
            runCatching { createFavorites(db) }
        }
        // v6 → v7（r233 · 乙-44）：分支 —— messages 补 parent_id/branch 两列 + branch_active 表。
        //   ★ 同一条教条：NOT NULL DEFAULT ⇒ 老行取默认（原始分支），✗ 不动老数据、✗ 不重建表。
        //   （即便 ALTER 被吞，onOpen 的 ensureColumns 也会补上 ⇒ 双保险）
        if (oldVersion < 7) {
            runCatching { db.execSQL("ALTER TABLE messages ADD COLUMN parent_id INTEGER NOT NULL DEFAULT 0") }
            runCatching { db.execSQL("ALTER TABLE messages ADD COLUMN branch INTEGER NOT NULL DEFAULT 0") }
            runCatching { createBranchActive(db) }
        }
        // v7 → v8（r234 · 乙-45 · A5）：技能库 —— 新表 skills（✗ 不动老表、✗ 不动老数据）。
        //   ★ 同一条教条：新表用 IF NOT EXISTS 幂等建（即便这里被吞，onOpen 的 runCatching 也会补上 ⇒ 双保险）
        if (oldVersion < 8) {
            runCatching { createSkills(db) }
        }
        // ★★ r293：技能目录版 —— skills 补 dir_name（幂等补列；✗ 不升 VERSION）。
        //   personas 补 enabled_skills（同上）。老数据取默认空 ⇒ 迁移时就地物化 + 默认不启用。
        runCatching { ensureColumns(db, "skills", listOf("dir_name" to "TEXT NOT NULL DEFAULT ''")) }
        runCatching { ensureColumns(db, "personas", listOf("enabled_skills" to "TEXT NOT NULL DEFAULT ''")) }
        // v8 → v9（r236 · 乙-47）：MCP 服务器 —— 新表 mcp_servers（✗ 不动老表、✗ 不动老数据）。
        //   ★ 同一条教条：新表用 IF NOT EXISTS 幂等建（即便这里被吞，onOpen 的 runCatching 也会补上 ⇒ 双保险）
        if (oldVersion < 9) {
            runCatching { createMcpServers(db) }
        }
        // v9 → v10（r237 · 乙-48 · A6）：世界书（World Info）—— 两张新表 worldbooks / world_entries
        //   （✗ 不动老表、✗ 不动老数据）。★ 同一条教条：IF NOT EXISTS 幂等建（即便这里被吞，
        //   onOpen 的 runCatching 也会补上 ⇒ 双保险）
        if (oldVersion < 10) {
            runCatching { createWorldBooks(db) }
            runCatching { createWorldEntries(db) }
        }
        // v10 → v11（r241 · 乙-52 · A11）：工作区「可写目录白名单」—— workspaces 补一列 write_dirs。
        //   ★ 同一条教条：NOT NULL DEFAULT '' ⇒ 老行取默认（= 只用自己 root_dir ⇒ 最小权限），
        //     ✗ 不动老数据、✗ 不重建表。（即便 ALTER 被吞，onOpen 的 ensureColumns 也会补上 ⇒ 双保险）
        if (oldVersion < 11) {
            runCatching { db.execSQL("ALTER TABLE workspaces ADD COLUMN write_dirs TEXT NOT NULL DEFAULT ''") }
        }
        // ★★ r274（P2 · 标未读）：**不升 VERSION**（保持 11）—— ★ 走本文开头那条教条：
        //   「幂等补列、**不靠版本号**」⇒ conversations.unread 由 onOpen 的 ensureColumns 幂等补上。
        //   ★ 好处（实测踩到才补的教训）：不升版本 ⇒ 旧版 App（VERSION=11）也能开这个库
        //     （多出来的 unread 列它不用），不会报 “Can't downgrade database from version 12 to 11”。
        // ★★ 2026-12-05：会话标签（conversations.tags）+ 会话小结表（conv_notes）—— 同一条教条，**不升版本**：
        //   列由 onOpen 的 ensureColumns 补，表由 onCreate/onOpen 的 createConvNotes 幂等建。
        //   旧版 App 照样能开（多的列/表它不碰）。
        runCatching { ensureColumns(db, "conversations", listOf("tags" to "TEXT NOT NULL DEFAULT ''")) }
        runCatching { createConvNotes(db) }
        runCatching { ensureColumns(db, "conv_notes", listOf("last_seq" to "INTEGER NOT NULL DEFAULT 0")) }
        // ★★ 2026-12-05：`usage_log.source`（这一发花在哪家：连接名 / 供应商）—— 幂等补列，不升版本
        runCatching { ensureColumns(db, "usage_log", listOf("source" to "TEXT NOT NULL DEFAULT ''")) }
        runCatching { ensureColumns(db, "world_entries", listOf("inject_depth" to "INTEGER NOT NULL DEFAULT 0")) }
        // ★★ 2026-12-05：**消息全文索引**（FTS5，external-content，跟着 messages 走）。
        //   同样**不升 VERSION**：虚表/触发器都 IF NOT EXISTS，旧版 App 开库不受影响。
        runCatching { ensureMessageFts(db) }
    }

    /**
     * ★★ 2026-12-05：FTS5 全文索引（`message_fts`）。
     *
     * 口径：
     *   · **external content**（`content='messages'`）⇒ 不复制正文，触发器同步；省一倍空间
     *   · 分词优先 `trigram`（中文子串能搜，SQLite ≥3.34）；不支持就退 `unicode61`；
     *     再不行就**整个关掉**（[ftsReady] = false）⇒ 检索照旧走 LIKE，不会因此坏掉
     *   · 建好后 `rebuild` 一次把老消息灌进去（只在新表第一次建时做）
     *   · 查询门槛由调用方判（trigram 至少要 3 个字），这里只负责"有没有"
     */
    private fun ensureMessageFts(db: SQLiteDatabase) {
        val exists = runCatching {
            db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='message_fts'", null).use { it.moveToNext() }
        }.getOrDefault(false)
        if (!exists) {
            val created = runCatching {
                db.execSQL(
                    "CREATE VIRTUAL TABLE message_fts USING fts5(" +
                        "content, content='messages', content_rowid='id', tokenize='trigram')"
                )
            }.isSuccess || runCatching {
                db.execSQL(
                    "CREATE VIRTUAL TABLE message_fts USING fts5(" +
                        "content, content='messages', content_rowid='id', tokenize='unicode61')"
                )
            }.isSuccess
            if (!created) {
                ftsReady = false
                return
            }
            runCatching { db.execSQL("INSERT INTO message_fts(message_fts) VALUES('rebuild')") }
        }
        runCatching {
            db.execSQL(
                "CREATE TRIGGER IF NOT EXISTS msg_fts_ai AFTER INSERT ON messages BEGIN " +
                    "INSERT INTO message_fts(rowid, content) VALUES (new.id, new.content); END"
            )
            db.execSQL(
                "CREATE TRIGGER IF NOT EXISTS msg_fts_ad AFTER DELETE ON messages BEGIN " +
                    "INSERT INTO message_fts(message_fts, rowid, content) VALUES ('delete', old.id, old.content); END"
            )
            db.execSQL(
                "CREATE TRIGGER IF NOT EXISTS msg_fts_au AFTER UPDATE ON messages BEGIN " +
                    "INSERT INTO message_fts(message_fts, rowid, content) VALUES ('delete', old.id, old.content); " +
                    "INSERT INTO message_fts(rowid, content) VALUES (new.id, new.content); END"
            )
        }
        ftsReady = true
    }

    companion object {
        const val NAME = "nephari.db"
        // ★★ r234（乙-45 · A5）：7 → 8（新增 skills 技能库表）
        // ★★ r236（乙-47）：8 → 9（新增 mcp_servers MCP 服务器表）
        // ★★ r237（乙-48 · A6）：9 → 10（新增 worldbooks / world_entries 世界书两表）
        // ★★ r241（乙-52 · A11）：10 → 11（workspaces 补 write_dirs 可写目录白名单）
        // ★★ r274（P2）· 标未读：**保持 11** —— unread 列走 ensureColumns 幂等补，✗ 不升版本号
        const val VERSION = 11

        /**
         * ★★ 2026-12-05：FTS5 是否可用（进程内缓存；关掉就一直走 LIKE）。
         *   ★ 只影响"搜得快不快"，不影响"搜得到搜不到"。
         */
        @Volatile var ftsReady: Boolean = false
            private set

        /** 运行时发现 FTS 用不了（虚表缺了/语法不支持）⇒ 关掉，整套退回 LIKE */
        fun markFtsBroken() { ftsReady = false }
    }
}
