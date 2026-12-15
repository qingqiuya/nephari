package top.nephari.tools

/**
 * ★★ 子代理「可读文件」的**纯路径逻辑**（2026-12-04）。
 *
 * 为什么要单独一个文件：判断逻辑必须是**纯函数**，能在单测里跑
 * （⛔ 单测里不碰 Android `Context` / `Prefs` —— 挂载清单由调用方以参数注入）。
 *
 * 口径（设计汇总 2026-12-01 第三条，选 A：复用「文件管理（挂载）」清单）：
 *   · 合法根 = `Prefs.mountList()` 里的目录（`"path|ro"` 取 `|` 前那段，必须是绝对路径）
 *   · 主助手声明的 `readablePaths` 必须是某个合法根的**本身或后代**
 *   · 前缀比较按**路径段边界**：`/a/b` 放行 `/a/b/c`，**不放行** `/a/bc`
 *   · 先规范化再比较：折叠 `//`、去尾斜杠、解析 `.`/`..`；`..` 逃到根之上 ⇒ 非法
 *   · 挂载清单为空 ⇒ **任何**路径都不合法（失败的默认值必须是关 ✗「全放」）
 */
internal object PathScope {

    /**
     * 规范化成绝对路径；非法返回 `null`。
     *   `/a/b//c/` → `/a/b/c` ／ `/a/b/../c` → `/a/c` ／ `/../x`（逃出根）→ `null` ／ 相对路径 → `null`
     */
    fun normalize(path: String?): String? {
        val raw = path?.trim().orEmpty()
        if (raw.isEmpty()) return null
        if (!raw.startsWith("/")) return null          // 只认手机侧绝对路径
        val segs = ArrayList<String>()
        for (seg in raw.split('/')) {
            when (seg) {
                "", "." -> continue                    // `//` 与 `/.` 都无意义
                ".." -> {
                    if (segs.isEmpty()) return null    // 逃到根之上 ⇒ 非法（✗ 不夹到 `/`）
                    segs.removeAt(segs.size - 1)
                }
                else -> segs.add(seg)
            }
        }
        return "/" + segs.joinToString("/")
    }

    /** `path` 是否落在 `root` 之内（root 本身也算）；边界按路径段，不按字符前缀 */
    fun isWithin(path: String?, root: String?): Boolean {
        val p = normalize(path) ?: return false
        val r = normalize(root) ?: return false
        if (r == "/") return true                      // 根目录当根 ⇒ 全放（但清单里几乎不会是它）
        return p == r || p.startsWith("$r/")
    }

    /** `path` 是否落在 `roots` 里任意一个之内 */
    fun isReadable(path: String?, roots: List<String>): Boolean {
        val p = normalize(path) ?: return false
        return roots.any { isWithin(p, it) }
    }

    /**
     * `Prefs.mountList()` 的行 → 合法根清单。
     * 元素形如 `"/sdcard/Download|ro"`：取 `|` 前那段，规范化，去掉非绝对/非法项，去重保序。
     */
    fun rootsFromMountLines(lines: List<String>): List<String> {
        val out = ArrayList<String>()
        for (line in lines) {
            val p = normalize(line.substringBefore('|'))
            if (p != null && p !in out) out.add(p)
        }
        return out
    }

    /**
     * 主助手声明的路径 → (合法的 readable, 被丢弃的 badPaths)。
     *   · readable 存**规范化后**的路径（下游比较/日志口径统一）
     *   · badPaths 存**原样**（让人看得见到底丢了什么）
     */
    fun partition(declared: List<String>, roots: List<String>): Pair<List<String>, List<String>> {
        val readable = ArrayList<String>()
        val bad = ArrayList<String>()
        for (d in declared) {
            val q = d.trim().removePrefix("host:")
            val n = normalize(q)
            if (n != null && isReadable(n, roots)) {
                if (n !in readable) readable.add(n)
            } else {
                bad.add(d)
            }
        }
        return readable to bad
    }
}

/**
 * 子代理「能不能开文件读取」的一次性决策结果。
 *
 * @param readable     真正放行的路径（规范化后，已确认在挂载白名单内）
 * @param badPaths     被丢弃的声明路径（原样；只做说明，不参与授权）
 * @param openReadFile 是否把 `host_read_file` 给子代理
 * @param denyReason   没开文件读取的**原因**（开了 ⇒ `null`）；要原样写进结果 note
 */
internal data class ReadableGrant(
    val readable: List<String>,
    val badPaths: List<String>,
    val openReadFile: Boolean,
    val denyReason: String?,
)

/**
 * ★ runDelegate 的「可读路径」决策 —— **纯函数**，挂载清单由调用方注入（`Prefs.mountList()`）。
 *
 * 开文件读取要**同时**满足：① 用户挂载清单非空且声明里至少有一条落在其内；② 当前档位拿得到系统工具。
 * 任何一条不满足 ⇒ `openReadFile = false`（✗ 不加 host_read_file），并给出人能读懂的原因。
 */
internal fun grantReadable(
    mountLines: List<String>,
    declared: List<String>,
    systemTools: Boolean,
): ReadableGrant {
    val roots = PathScope.rootsFromMountLines(mountLines)
    val (readable, bad) = PathScope.partition(declared, roots)
    if (readable.isEmpty()) {
        val why = when {
            roots.isEmpty() ->
                "用户没有配置任何挂载目录（设置→文件管理（挂载）为空）⇒ 子任务不开放文件读取"
            declared.isEmpty() ->
                "没有声明 readablePaths ⇒ 不开放文件读取"
            else ->
                "声明的路径都不在用户挂载白名单内 ⇒ 不开放文件读取"
        }
        return ReadableGrant(readable, bad, false, why)
    }
    if (!systemTools) {
        return ReadableGrant(
            readable, bad, false,
            "当前档位没有系统工具权限（拿不到 host_read_file）⇒ 不开放文件读取",
        )
    }
    return ReadableGrant(readable, bad, true, null)
}

/**
 * ★ `runTool()` **唯一判口**里的那道闸 —— 返回拒绝串；`null` = 放行。
 *
 * `scope == null`（主对话）⇒ **恒放行、零校验**（行为与加闸之前完全一致）。
 * `scope != null`（子代理）⇒ 白名单 → 禁止派生 → 文件路径必须在 `readablePaths` 之内。
 */
internal fun scopeReject(scope: ToolScope?, name: String, path: String): String? {
    if (scope == null) return null
    if (name !in scope.allowed) return "工具不可用：$name（子任务未授权）"
    if (name == "delegate" && !scope.allowDelegate) return "工具不可用：delegate（子任务不能再派生）"
    // ★★ 2026-12-04：子代理也**看不到/管不了**兄弟任务（就算有人把名字塞进白名单）
    if ((name == "delegate_status" || name == "delegate_cancel") && !scope.allowDelegate)
        return "工具不可用：$name（子任务不能查看/管理子任务）"
    if (name == "host_read_file" && !PathScope.isReadable(path, scope.readablePaths)) {
        val allowedText =
            if (scope.readablePaths.isEmpty()) "无可读路径（用户挂载清单为空或本次没声明）"
            else scope.readablePaths.joinToString("、") + " 及其子目录"
        return "工具不可用：host_read_file —— 路径「${path.ifBlank { "（空）" }}」不在子任务的可读范围内" +
            "（只允许 $allowedText）"
    }
    return null
}
