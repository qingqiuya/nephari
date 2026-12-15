import java.security.MessageDigest

// 依赖刻意保持最小：Compose + 一个 HTTP client + 内置 JSON(org.json)
// 依据开工单 §三：**不沿用整套依赖表**（那套 3.0GB 都没编完）
plugins {
    id("com.android.application")
    // AGP 9：Kotlin 支持内置，不再 apply org.jetbrains.kotlin.android
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")   // Nav3 的路由要 @Serializable
}

android {
    // ★ 别 strip 我们的可执行体（它是以 .so 名义装的 proot）
    packaging {
        jniLibs {
            keepDebugSymbols += "**/libproot-exec.so"
            useLegacyPackaging = true   // ★ 让 lib 落地到 /data/app/.../lib/arm64/（否则 App 无法 exec proot）
        }
    }

    namespace = "top.nephari"
    // ★ 2026-11-27：compose-bom 2026.11.01 的 AAR 要求 37.1+ ⇒ 抬到 37.2（SDK 里已装 platform 37.2）
    compileSdk = 37
    compileSdkMinor = 2

    defaultConfig {
        applicationId = "top.nephari"
        minSdk = 26
        targetSdk = 37
        // ★★ 2026-10-11（作者「**确定一下 档位问题没问题了**」）—— **r316 / 0.8.77-capfix**
        //   ★ 这一问查出一个**致命 bug**（r314 引入、r315 也带着）：
        //     `BOX_DROP_CAPS` 只给**第一个**能力加了 `-` 前缀（写成 `-a,b,c…`），
        //     而 setpriv 要求**每个都带**（`-a,-b,-c…`）⇒ 报 `bad capability string`
        //     ⇒ **「盒中 root」档根本起不来，整个沙盒不可用**。
        //     （r314/r315 的包在真机上装上去，沙盒会判失败 —— 幸而自检会如实报，不静默）
        //   修：
        //     · 常量改成**自带前缀**；`setprivArgs()` 里不再补 `-`
        //     · ★ 新增 `preflightSetpriv()` **参数预检**：起沙盒前用**同一串参数**空跑 `/bin/true`
        //       ⇒ 参数有一个字不对就**立刻如实报**，✗ 不再等真机才发现
        //   实跑核对（devbox2 · x86 · 同一套 util-linux，等价 rootfs 里那份）：
        //     `CapBnd 000001ffffffffff → 000001f1b494cfff` ｜ `mknod` → 不允许的操作 ｜
        //     `mount` → permission denied（不裁的对照：能挂上）｜ `chown` → 正常（apt 那类活没误伤）
        //
        //   r315 记录：MCP 修 6 处 ＋ 11 个单测（be78a27）；helper 未动
        //   r314 记录：沙盒口径改回 uid 0（盒中 root / 真 root）＋ Node 26.11.1 ＋ 19 个包；
        //              资产标记 13.7-node26-tools-r314-20261011（r318 起 → 13.7-node26-tools-r318-20261017：底座补 libatomic1）
        // ★★ 2026-10-11（作者装机试玩时暴露）—— **r317 / 0.8.78-authfix**
        //   ★ 修「**没配 key 时发空 Bearer**」：原来（多处）无条件写
        //       `.addHeader("Authorization", "Bearer $apiKey")`
        //     ⇒ key 空时发出去的是 `Authorization: Bearer `（后面空的）⇒ 服务器回
        //       `401 Authentication Fails (auth header format should be Bearer sk-...)`
        //     ⇒ **听起来像"格式写错了"，其实是"压根没给 key"**，把排查带偏；
        //       而且**不需要认证的端点**（本地 Ollama / 自建网关 / 内网代理）也会被这个空 Bearer 拒掉。
        //   改动范围：
        //     · `engine/OpenAiCompatClient.kt` 4 处（聊天 / 流式）—— 新增 `authIfPresent()` 统一
        //     · `speech/Tts.kt` 3 处 · `speech/Asr.kt` 1 处 · `speech/TtsVendors.kt` 2 处
        //   ★ `data/ModelStore.kt` 与 `net/McpClient.kt` 一直是判空的 ⇒ 本次只是**把口径统一**。
        //   ⚠️ 仍未替用户报「没配 key」—— 那该由上游判据（AgentEngine 的 hasModel 那类）给。
        //
        //   r316 记录：修 r314 引入的 setpriv 参数错（盒中 root 档起不来）＋ 加参数预检
        //   r315 记录：MCP 修 6 处 ＋ 11 个单测
        // ★★ 2026-11-27 **r321 / 0.8.83-watch**（作者：「那就编译」）
        //   自 r320 起**一直没出包**的三个提交，本次一并带上：
        //     · `eb0df6a` 条件监控 `local_watch`：每 N 分钟后台查一次，模型自判 DONE/WAIT，
        //       达成通知、到期自动停
        //     · `5fade8a` 钩子 `mcpadd`：加/连一条 MCP 服务器
        //     · `12b2b34` 钩子 `mcpdel`：删 MCP 服务器
        //   签名不变（`keys/nephari-release.jks` 的固定 release key）⇒ 可直接 `install -r` 覆盖 r320
        //
        // ★★ 2026-11-27 起重定版本号规则（作者：「测试版统一用 beta 0.x.x」）
        //   · 以后**测试版**统一写成 `beta 0.x.y`，不再用 `rNNN / 0.8.x-xxxx` 那套
        //   · 递增规则（作者 2026-11-27 定）：**小改 / 修 bug 就动最后一位**（0.1.0 → 0.1.1），
        //     成块的新功能才动中间那位（0.1.x → 0.2.0）；不能跳着乱走
        //   · `versionCode` 仍单调递增（不能降，否则装不上）—— r321 之后接 322
        //   · 底座（沙盒 rootfs）的资产标记跟着同步成同一个串，方便「资产 vs 已解包」比对
        //   · 正式发布若换另一套编号，另行约定；本条只管测试版
        //   · 2026-11-27 beta 0.2.0：沙盒工具自动注册 + 图表失败回灌 + 对话概览（成块新功能 ⇒ 动中位）
        //   · 2026-11-27 beta 0.3.0：公式渲染（KaTeX 的 Kotlin 移植 bettertext）+ 行内/独立两种口径
        //   · 2026-11-27 beta 0.4.0：备份两条出口 —— 本地快照/自动备份真正跑起来 ＋ WebDAV 副本
        //   · 2026-11-27 beta 0.5.0：技能搜索与导入修复 ＋ 用量页 7/30/90 ＋ 图片块（png/jpg/webp/heif/svg）
        //   · 2026-11-27 beta 0.5.1：图片块补齐动图（GIF/动 WebP）＋ content:// 真机验过 ＋ 静态图按宽高比占位
        //   · 2026-11-27 beta 0.5.2：音频块（mp3/m4a/aac/wav/ogg/opus/flac；播放·暂停·拖动·单条在播）
        //   · 2026-11-27 beta 0.5.3：长代码块折叠（>16 行折起来，展开/收起，流式中不折）
        //   · 2026-11-27 beta 0.5.4：音频块改成**语音条**（一行：圆键·波形·时长，波形可拖定位）
        //   · 2026-11-27 beta 0.5.5：**状态栏图标跟着主题走**（原来浅图标压浅背景 ⇒ 时间/电量看不见）
        //   · 2026-11-27 beta 0.5.6：媒体提示词规约（告诉模型怎么发图 / 发语音，渲染器才不白做）
        //   · 2026-11-28/29 beta 0.6.0：**界面统一 + 单一输入栏**（成块新功能 ⇒ 动中位）
        //       · 全 UI 字阶/颜色/间距/圆角/浮层/按钮 统一到 token（55 个 Kotlin UI 文件、守卫脚本跟着上）
        //       · 输入栏只留一体化这一款：整行编辑 + 下排固定搜索/思考/唯一加号/主操作；
        //         空输入主键=语音，有草稿=发送，生成中=停止 + 独立「排队」次操作
        //       · 底边 Token 用量条（平时不显示文字，点开详情）、内嵌工具宫格（推挤聊天，不是弹层）
        //       · 应用图标换成云朵图；去掉「设置→输入框样式」双款入口（旧 b 偏好无损归一为 A）
        //       · 签名不变（`keys/nephari-release.jks`）⇒ 可直接 `install -r` 覆盖 r320 及后续 beta
        //   · 2026-12-05 beta 0.6.4：**修 401 governor**（连接池里配了 key、聊天却发不出去 ——
        //       `AgentEngine.client()` 裸读 `Prefs.apiKey`、不回落连接 key；`ChatApiFactory.of` 加兜底层）。
        //   · 2026-12-05 beta 0.6.5：**把 key 解析收成唯一出口**（同一类漏洞的根治）——
        //       `Prefs.resolveEndpoint` / `Prefs.effectiveKey`（→ `KeyChain.pick`）成了全项目唯二入口，
        //       `AgentEngine` / `TitleGen` / `MemoryDream` / `HistoryCompressor` / `VisionRouter` /
        //       `TavernModelSeat` / `PdfTool` / `ContextTools` / `Asr` / `ImageGenClient`
        //       全部改成走它；`ChatApiFactory.of(Endpoint)` 成为主入口。新增 KeyChainTest（5 例）。
        //   · 2026-12-05 beta 0.6.6：**酒馆页面 v2**（作者：「页面需要修改」→「只做单人」）——
        //       公共屏从「一整块 board 字符串」改成**结构化行**（window/card/speech/whisper/act/ending），
        //       补上**我的台牌**（角色 / 阵营 / 角色说明 / 私密线索）、轮次与拍名、座位条与行动面板。
        //       数据全来自真人自己的 `packView`（`Snapshot.of` 读全量 log 含密谈，✗ 不能上屏）；
        //       新增 `TavernProjectionTest`（5 例：结构化 / 台牌 / 不漏键名 / 密谈不串屏 / board 同源）。
        //   · 2026-12-05 beta 0.6.7：**酒馆气泡改成和聊天页同一套**（作者：「气泡什么的可以参照聊天嘛」）——
        //       把聊天 `Bubble` 里那层纯视觉（`Surface` + 配色 + 大圆角 + 最大宽度）抽成 `ui/BubbleSurface.kt`，
        //       聊天页与酒馆页共用；发言行改用 `RichBody`（与聊天正文同一套富文本）。
        //       `TavernLine` 拆出 `speaker` / `target`（名字在气泡外，正文在气泡里）。
        //   · 2026-12-05 beta 0.6.8：酒馆页的 `Button` / `OutlinedButton` / `OutlinedTextField`
        //       全部换成共享别名 `NephButton` / `NephOutlinedButton` / `NephTextField`
        //       （`tools/check-ui-components.py` 才 PASS；高度/圆角/按压动画跟其它页一致）
        //   · 2026-12-05 beta 0.6.9：**一人一色的发言气泡**（作者：「不同的人气泡颜色不一样」）——
        //       `TavernLine.seat` 带出说话人座位（1 起）；`ui/SeatTone.kt` 从 M3 的
        //       primary/secondary/tertiary 三族做色相跳档 ＋ 与 surface 混合，得 6 个可辨浅底；
        //       座位圆点与发言名字用同一套色谱，颜色才能和人对上。
        //   · 2026-12-05 beta 0.6.10：**会话检索工具**（作者：「会话能不能搜关键词 模型能不能调用搜索" +
        //       "会话关键词来确定东西」）—— `history_search`（标题+正文，只看当前人格，回 id/标题/时间/80 字片段）
        //       ＋ `history_read`（last:N / around:消息id，单条 400 字上限）。逻辑在 `data/HistoryIndex.kt`（可单测）。
        //       这是「会话记忆」三步的第一步；后两步（标签、小结）还没做。
        //   · 只改代码、**没换底座资产** ⇒ `assets/nephari-asset-version` 保持 `beta-0.1.2`（不重解包）
        //   · 2026-12-05 beta 0.7.2：**媒体 provider（图 / 视频）管理页** —— 媒体 provider 复用模型池连接
        //       （不另存 key）；某模型标「能出图 / 能出视频」（IMAGE_OUT / VIDEO_OUT，MANUAL 锁）⇒ 进媒体页；
        //       新增 SlotRole.VIDEO + `video_gen` 工具（xAI 式异步：提交 /videos/generations → 轮询 /videos/{id}）；
        //       聊天里 mp4 走新 `VideoBlock`（VideoView，点 ▶ 才播）；配额图 20/天、视频 5/天各自可调。
        //   · 只改代码、**没换底座资产** ⇒ assets 版本保持 beta-0.1.2
        //   · 2026-12-05 beta 0.7.3：**视频多厂家协议** —— data/VideoApi.kt 收口 9 家的路径/认证/请求体/状态词
        //       （xAI / 火山方舟 Seedance / 阿里百炼 Wan / 智谱 CogVideoX / MiniMax 新旧两代 / Vidu / 可灵 / 通用）；
        //       Connection 加 videoApi（空=按 Base URL 推断）+ mediaParams（GroupId 之类附加查询参数）；
        //       媒体页详情可选接口规范、填附加参数；时长/分辨率/比例按各家白名单归一。
        //   · 2026-12-05 beta 0.7.4：**删掉 Sora 协议**（官方 2026-09-24 已停服，作者「删了删了 先不打包」）
        //       ⇒ 只剩 8 家。★ 本版**没有打包**（要出包时再打）
        //   · 2026-12-05 beta 0.7.5：**删掉酒馆的「脚本演示」入口**（只剩 AI 局；引擎里的脚本座位保留给单测/Replay）。
        //       旧脚本存档不再支持继续，只给「删掉旧存档」。★ **未打包**
        //   · 2026-12-05 beta 0.7.6：**剧本让用户自己写**（不提供剧本）—— 新 `StorySetting` + 剧本编辑页；
        //       标题/背景/地点必填，六个人名与三阵营任务可选；旁白按用户的地点/人名念。★ **未打包**
        //   · 2026-12-05 beta 0.7.7：**酒馆改成「纯桌面」**（作者定调：狼人杀只是场景之一，不用固定角色，
        //       规则和工具交给人或模型）—— 座位 + 公开记录 + 密谈 + 下一拍 + 存档续局；
        //       不再有阵营/角色/胜负判定；App 不再依赖引擎（tavern-engine 模块当日已删除）。★ **未打包**
        //   · 2026-12-05 beta 0.7.8：**阵营做成频道（工具，不是规则）** —— 座位带 faction 标签，同标签共用一条
        //       只有成员看得到的频道；可开「阵营聊天」让每拍同阵营 AI 先私下各说一句；
        //       顺手修了屏幕把别人的密谈也画出来的洞（上下文本来是对的，UI 没过滤）。★ **未打包**
        //   · 2026-12-05 beta 0.7.9：**规则自定义 + 台本交给裁判** —— 桌面设置加「本桌规则」；桌面加「加规则」
        //       （任何人都看得到，之后每拍提示词都带着）；裁判提示词改成"可以定规则/判结果"，只不许替玩家说话。★ **未打包**
        //   · 2026-12-05 beta 0.8.0：补三件「说了没做」—— ① 会话标签/小结有界面入口了（原来只有 history_note 工具）；
        //       ② 模型级提示词（连接→模型行 ⋮ →「模型提示词…」，追加 system 末尾、换模型即换）；
        //       ③ 子代理可申请 video_gen。★ **未打包**
        //   · 2026-12-05 beta 0.8.1：**消息 FTS5 全文索引**（message_fts，external-content + 触发器同步；
        //       trigram 优先、退 unicode61、再不行整个关掉走 LIKE；history_search 先走 MATCH，0 命中/短词退回 LIKE）。
        //       ★ 不升 DB VERSION（虚表/触发器都幂等）★ **未打包**
        //   · 2026-12-05 beta 0.8.2：**用量页热力图**（近三个月 token 量，GitHub 风格周列）——
        //       UsageStore.dailyTokens 一条 SQL；分档按非零天四分位，别让一个爆量日压死其余。★ **未打包**
        //   · 2026-12-05 beta 0.8.3：补最后两样 —— ① `usage_log.source`（钱花在哪家）记账 + 用量页「按来源」；
        //       ② 世界书新增「对话中（第 N 条之前）」注入位置（at-depth，插 user 消息），条目编辑页可选 + 填深度。★ **未打包**
        versionCode = 363
        versionName = "beta 0.8.7-think-time"
        // ★★ abiFilters（评审 44 号）：**只留 arm64-v8a**。
        //   我们的 native 依赖不止 ONNX 一个（还有 proot / libproot_loader）——
        //   这里是**全局配置**，一处生效；做的时候要确认它真的覆盖到每个 AAR。
        //   ⚠️ 代价：32 位设备装不了（家里测试机全 arm64 ⇒ 够用；
        //      将来真要支持 32 位，得连 proot/loader 一起加 32 位版，不是加个 ABI 名字的事）
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    /**
     * ★★ 2026-10-17（作者：「签名那条」）：**固定签名** —— 不再依赖构建机的 `~/.android/debug.keystore`。
     *
     * 为什么：那玩意儿是 JDK 自动生成的，构建机重装 / 换 gradle 环境就会换一把新的
     * ⇒ 签名不一致 ⇒ 只能**卸载重装** ⇒ 卸载会销毁 Android Keystore 的密钥 ⇒
     *   保险柜里的模型 key / ChatGPT 登录 / MCP OAuth 授权**一次全废**（10-17 早上刚吃过一次）。
     *
     * 现在：用仓库外保存的那份（`keys/nephari-debug.keystore`，NAS 也有一份），
     * 构建机怎么重装都还是同一把 key ⇒ `adb install -r` 能一直覆盖，不丢数据。
     * ★ 文件不进 git（见 .gitignore）；路径可用环境变量 NEPHARI_KEYSTORE 覆盖。
     */
    signingConfigs {
        getByName("debug") {
            // ★★ 2026-10-18：优先用**固定 release keystore**（换签名这一次之后，以后永久一致）；
            //   没有它才退回固定的 debug keystore（两者都在仓库外 keys/，见 .gitignore）
            val relKs = file(System.getenv("NEPHARI_RELEASE_KEYSTORE") ?: "${rootDir}/keys/nephari-release.jks")
            val relPassFile = file("${rootDir}/keys/nephari-release.jks.pass")
            val dbgKs = file(System.getenv("NEPHARI_KEYSTORE") ?: "${rootDir}/keys/nephari-debug.keystore")
            when {
                relKs.exists() && relPassFile.exists() -> {
                    storeFile = relKs
                    storePassword = relPassFile.readText().trim()
                    keyAlias = "nephari"
                    keyPassword = storePassword
                }
                dbgKs.exists() -> {
                    storeFile = dbgKs
                    storePassword = "android"
                    keyAlias = "androiddebugkey"
                    keyPassword = "android"
                }
            }
        }
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }

    // ★ Q9 单测（2026-09-25）：没真机也要能**真跑**一遍存储层（写入后 dump sp / 迁移 / 脱敏）
    //   returnDefaultValues：android.util.Log 等在单测里返回默认值，不抛 "not mocked"
    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // ★★ r246（乙-57 · 第 4 件）：设置「关于」页要读**构建期常量**（版本名/版本号/包名/构建类型）
    //   ⇒ 必须开 BuildConfig 生成（AGP 8+ 默认关，不开就没有 top.nephari.BuildConfig）
    buildFeatures { compose = true; buildConfig = true }

    // ★ r4：rootfs 素材是 tar.xz，别再让 aapt 压一遍（压不动，还拖慢安装）
    androidResources {
        noCompress.add("xz")
    }
}

// Kotlin 2.4：jvmTarget 必须走 compilerOptions DSL（旧的 kotlinOptions.jvmTarget 已判错）
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// ★★ D3 · proot 产物指纹校验 —— 2026-09-25 作者
//   背景：proot 原来是「本地脚本产物」⇒ 不可复现 ⇒ 别人没法验（`32` §二）
//   四样（版本/开关/loader 落点/指纹）见 BUILD.md §4.1
//   ⚠️ 换 proot 产物时必须**同时**更新这里的 md5 和那份文档 —— 否则就是悄悄换了个二进制
val prootExpected = mapOf(
    "libproot-exec.so"   to "5072aac2782b77591ed15f52ed57fc38",
    "libproot_loader.so" to "bb26f2ce9cb375006c6b90baee95084a",
)
val verifyProotArtifacts = tasks.register("verifyProotArtifacts") {
    description = "校验 jniLibs 里 proot 两个产物与 D3 记录的指纹一致"
    group = "verification"
    doLast {
        val dir = layout.projectDirectory.dir("src/main/jniLibs/arm64-v8a").asFile
        prootExpected.forEach { (name, want) ->
            val f = dir.resolve(name)
            if (!f.exists()) throw GradleException("D3: 缺少 $name（应放在 src/main/jniLibs/arm64-v8a/）")
            val got = MessageDigest.getInstance("MD5").digest(f.readBytes())
                .joinToString("") { "%02x".format(it) }
            if (got != want) throw GradleException(
                "D3: $name 指纹不符！\n  期望 $want\n  实际 $got\n" +
                "  ⇒ 若确实换了 proot 产物，请同时更新 BUILD.md §4.1 与本处的 md5")
        }
        println("D3 ✓ proot 产物指纹一致（${prootExpected.size} 个）")
    }
}
// ★★ 2026-12-06：许可证产物一致性校验 —— 改了清单/正文/NOTICE 却忘了重跑脚本时，构建直接失败
//   背景：App 内「关于 → 开源许可」读的是 assets 里那份合成产物，不是仓库根的 md；
//   两边一旦不同步，用户看到的与仓库声明的不一致（而 GPL/Apache-2.0 要求的正是「随分发提供」）。
//   做法：用临时路径重跑一遍生成脚本，与仓库里那份逐字节比对；不写回工作区，不会弄脏 git。
val genLicenseNotices = layout.projectDirectory.file("../tools/gen-license-notices.sh")
val licenseNoticesAsset = layout.projectDirectory.file("src/main/assets/licenses/open-source-notices.txt")
val verifyLicenseNotices = tasks.register("verifyLicenseNotices") {
    description = "校验 assets 里的许可证产物与 THIRD_PARTY_LICENSES.md / NOTICE / licenses 一致"
    group = "verification"
    // 只声明输入（不声明输出）⇒ 每次构建都跑；它只做一次拼接与比对，毫秒级
    inputs.files(
        layout.projectDirectory.file("../THIRD_PARTY_LICENSES.md"),
        layout.projectDirectory.file("../NOTICE"),
        layout.projectDirectory.dir("../licenses"),
    ).withPropertyName("licenseSources")
    doLast {
        val want = licenseNoticesAsset.asFile
        if (!want.exists()) throw GradleException("许可证产物缺失：$want\n  ⇒ 先跑 `bash tools/gen-license-notices.sh`")

        val tmp = File(temporaryDir, "open-source-notices.txt")
        val pb = ProcessBuilder("bash", genLicenseNotices.asFile.absolutePath, tmp.absolutePath)
        pb.directory(project.rootDir)
        pb.redirectErrorStream(true)
        val proc = pb.start()
        val log = proc.inputStream.bufferedReader().use { it.readText() }
        val rc = proc.waitFor()
        if (rc != 0 || !tmp.exists()) throw GradleException("生成许可证产物失败（rc=$rc）：\n$log")

        if (!tmp.readBytes().contentEquals(want.readBytes())) {
            throw GradleException(
                "许可证产物与源文件不同步：${want.name}\n" +
                    "  ⇒ 改了 THIRD_PARTY_LICENSES.md / NOTICE / licenses/ 之后要重跑：\n" +
                    "     bash tools/gen-license-notices.sh\n" +
                    "  （App 内「设置 → 关于 → 开源许可」读的就是这份产物）")
        }
        println("许可证产物 ✓ 与清单 / NOTICE / licenses 一致（${want.length()} 字节）")
    }
}
// ★ 用 matching+configureEach（不依赖 preBuild 的注册时机）
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(verifyProotArtifacts, verifyLicenseNotices) }

dependencies {
    // ★★ 2026-12-05：酒馆改成「纯桌面」后，tavern-engine 模块整个删掉了（作者：不用引擎判断规则，别限制规则）。
    //   想回看那份引擎：`git log -- tavern-engine` / `git show 28d3f91:tavern-engine/...`（历史里还在）。
    val composeBom = platform("androidx.compose:compose-bom:2026.11.01")
    implementation(composeBom)

    // ★★ 2026-10-17（作者转来的方案）：**PDF 工具** —— 逐页抽文本（PyMuPDF 的等价物）
    //   为什么不在沙盒里 pip install pymupdf：chroot 沙盒**没网**（验过 curl=000）⇒ 装不上；
    //   PdfBox-Android 是纯 Java、离线、能按页取文字（还能拿坐标），做工具够用。
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    // ★ 图标（20-UI图标规范）：只补核心集（Apache-2.0），**不引 material-icons-extended 整包**
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")

    // ★ 16KB 页对齐：显式钉住 graphics-path（原为 compose/androidx 传递依赖，被动跟版本）
    //   实测 1.0.0 / 1.0.1 / 1.1.0 的 libandroidx.graphics.path.so LOAD align 均为 0x4000；
    //   仅 1.0.0-beta02 及更早是 0x1000 ⇒ 钉 1.0.1 = 当前实际解析到的版本，零行为变化
    implementation("androidx.graphics:graphics-path:1.1.0")

    // 导航：AndroidX Navigation 3
    implementation("androidx.navigation3:navigation3-runtime:1.2.0-rc01")

    // ★ 向量：ONNX Runtime（**本地文件依赖**，不走远端仓库 —— 构建机离线也能编）
    //   用到的只有：OrtEnvironment / OrtSession / OnnxTensor
    //   ⚠️ 必须是 1.22.0 起：1.20.0 / 1.21.0 的 libonnxruntime4j_jni.so LOAD align=0x1000
    //      ⇒ 触发「Android 应用兼容性 —— 不符合 16 KB 对齐要求」；1.22.0 实测两条都是 0x4000
    //      （2026-09-25 作者：1.20✗ / 1.21✗ / 1.22✓ 逐版 readelf -l 实测）
    implementation(files("libs/onnxruntime-android-1.22.0.aar"))
    // ★★ 2026-10-17（B8）：离线语音唤醒 —— Vosk（Maven Central 有 AAR，含 arm64 so）
    //   ★ 为什么先不上 sherpa-onnx：它没有 Android 现成包（Maven 空、GitHub release 只有 linux），
    //     要用得自己 NDK 编；Vosk 的"语法白名单"同样能做到**任意中文短语、不改代码即生效、不用录音训练**。
    implementation("com.alphacephei:vosk-android:0.3.75")
    implementation("androidx.navigation3:navigation3-ui:1.2.0-rc01")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")   // Nav3 路由序列化

    // HTTP：只此一个
    implementation("com.squareup.okhttp3:okhttp:5.5.1")    // JSON：用系统内置 org.json，不引第三方
    // xz：展开 assets 里的 Debian rootfs（tar.xz）用
    implementation("org.tukaani:xz:1.10")

    // ★★ r188（2026-09-27）：JS 落主线 —— 本地工具 `local_js`（内置 QuickJS native 引擎）
    //   坐标在 Android 上解析到 `quickjs-kt-android` AAR（内含 libquickjs.so：arm64-v8a 924,936B，
    //   LOAD align=0x4000 ⇒ 满足 16KB 对齐）。体积增量已量过 ≈ +556 KiB。
    //   ⚠️ `substitute(quickjs-kt-android → quickjs-kt-jvm)` **只挂在 UnitTestRuntimeClasspath**
    //      （本地 JVM 单测要桌面 so）；**真机 APK 用的就是 android AAR** ⇒ 这里**不抄 substitute**。
    implementation("io.github.dokar3:quickjs-kt:1.0.18")

    // ★★ 2026-11-27 beta 0.3.0：**公式渲染（KaTeX）**
    //   为什么引库而不是自己写：数学排版（分数线/上标/根号/括号伸缩/TeX 宏）不是几百行能写的；
    //   bettertext 是第三方独立实现的 **KaTeX Kotlin 移植**（MIT，只发 JitPack）：
    //   Kotlin 解析 + 排版 + 打包 KaTeX 字体（540K），纯 Compose 画，不启 WebView、不联网。
    //   · `latex` 模块 api 依赖 `text` 模块 —— 它提供 BetterText（行内内容走基线、行高会跟着公式长高、
    //     公式照 KaTeX 的规则在关系符/二元运算符后折行），这是 Compose 自带 Text 做不到的（
    //     InlineTextContent 的占位符固定高、不参与基线 ⇒ 高公式会和上下行叠）。
    //   · 只引这两个模块，**不引它的 markdown/highlight**（我们自己的 RichBody 已经够用）。
    implementation(platform("com.github.re-ovo.bettertext:bom:v0.1.6"))
    implementation("com.github.re-ovo.bettertext:latex")

    // ---------------- ★ Q9 单测（只进 test classpath，不进 APK）----------------
    //   没真机 ⇒ 用纯 JVM 单测证：①密文落盘（无明文）②迁移幂等+不老丢 key ③toString/日志不留 key
    //   ★ Android 的 mock android.jar 里 org.json 是空壳 ⇒ 单测里补一份真实现
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
