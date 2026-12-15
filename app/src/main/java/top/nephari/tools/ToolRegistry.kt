package top.nephari.tools

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import top.nephari.engine.AgentEvent
import top.nephari.engine.AgentSession
import top.nephari.engine.ChatMsg
import top.nephari.exec.Caps
import top.nephari.exec.ExecTier

/**
 * 工具注册表 —— **按 `caps()` 过滤注册**
 *
 * 依据 `02-架构-从壳到root执行力.md` §2.5 原话：
 *   「三档都通过**同一个 `caps()`** 报告能力，工具清单按它过滤 ⇒ 同一份代码三种机器都能用；
 *     **拿不到的能力，那个工具干脆不注册**」
 *
 * ★ 两个路由面（别混）：
 *   · **沙盒内**（Debian 里跑）：`exec` —— root 档走 helper 的**真 chroot**；裸装档走 **proot**
 *   · **宿主面**（Android 命令）：`pm` / `am` / `settings` / `dumpsys` 这批 —— **必须在沙盒外**跑，
 *     而且只有 adb 档 / root 档拿得到（裸装档**不注册**）
 *
 * ⇒ 模型看到的工具清单 = 这台机器**真能办到**的事（不给它够不着的工具，省得它白试）
 */
object ToolRegistry {

    /** 宿主面工具（Android 命令）—— 需要 `caps.systemTools` */
    // ★★ 2026-09-26：动作**命名空间分家** —— `sandbox_exec`（沙盒域）vs `host_*`（宿主域）
    //   宿主域**永远没有“通用 rm / 任意命令”这种动作** ✗ —— 全语义化 ✓
    private val HOST_TOOLS = listOf(
        "host_settings_get" to "读系统设置：settings get <namespace> <key>",
        "host_settings_put" to "写系统设置：settings put <namespace> <key> <value>",
        "host_app_start" to "启动 App：am start -n <pkg/act>",
        "host_app_stop" to "停止 App：am force-stop <pkg>",
        "host_ui_dump" to "读界面层级：uiautomator dump（返回 XML 路径）",
        // ★★ 2026-09-26 r170：把 caps 表里的动作铺到工具面（管理类优先管理员 → su → adb）
        //   每条的“哪档能做 / 哪档做不到”按 caps 表**如实**写在描述里（做不到就明说，不假装成功）。
        "host_install" to "★静默装 APK（管理类：管理员→su→adb）。参数 = APK 路径（手机侧，可省 host: 前缀）",
        // ★★ 乙-6（r197）：往沙盒 rootfs 装【系统包】= **申请动作**（走唯一判口；helper 以 root 装 ⇒ 有许可、有痕迹）
        "host_pkg_install" to "★【申请动作】往**沙盒 rootfs** 里装一个系统包（apt）。★ 沙盒自己（proot·App uid）装系统包不该装 ⇒ 走这个**宿主域**动作：helper 以 **root** 装进 rootfs（**有许可、有痕迹**）。参数 = 包名（如 jq）。★ 默认【禁止】（到 设置→权限 里把 `host_pkg_install` 开成「每次问」/「自动」才可用）",
        "host_uninstall" to "★静默卸载（管理类：管理员→su→adb）。参数 = 包名。★危险动作，默认关（设置→权限 里开）",
        "host_hide" to "隐藏 / 冻结应用（管理类：管理员→su；★adb 做不到 ✗ 要 MANAGE_USERS）。参数 = pkg [false=取消隐藏]",
        "host_grant" to "授予运行时权限（管理类：管理员→su→adb）。参数 = pkg 权限（如 android.permission.CAMERA）",
        "host_revoke" to "撤销运行时权限（管理类：管理员→su→adb）。参数 = pkg 权限",
        "host_camera" to "禁用 / 启用相机（管理类·DO 专属：只有管理员→su，adb 做不到 ✗）。参数 = on|off",
        "host_keyguard" to "禁用 / 启用锁屏（管理类·DO 专属：只有管理员→su，adb 做不到 ✗）。参数 = on|off",
        "host_screencap" to "★截屏（操作类：su→adb；★管理员做不到 ✗ 没眼睛）。参数 = 输出路径（可省 host: 前缀，空=默认路径）",
        "host_input" to "★输入注入（操作类：su→adb；★管理员做不到 ✗ 没手）。参数 = input 参数（tap X Y / swipe … / keyevent N）",
        "host_dumpsys" to "读系统信息（操作类：su→adb）。参数 = dumpsys 参数（如 window / battery）",
        // ★★ 文件进出口（口径 21:03）：模型**只能申请** ✗不能自己加清单
        "host_fs_list" to "看沙盒现在能看见哪些手机目录（授权目录清单 + 申请中的）",
        "sandbox_mount" to "★【模型自己挂目录】把某个手机目录挂进沙盒（挂到 /mnt/phone/<名>，只读）。★ 只有用户开了「A · 全权授权」才直接生效；否则会被降级成一次【申请】。",
        "host_fs_request" to "★【只能申请】请用户把某个手机目录授权给沙盒（例 /sdcard/Download）。★ 模型不会自己加目录；用户同意后由 App 下发。",
        // ★★ 通用口（口径 20:09）：具名动作覆盖不到的活 —— **真·整机 root**，默认关
        "host_phone_root_exec" to "★【通用口·真·整机 root】直接跑一条命令（改系统 / 写系统文件 / 装东西）。★ **默认【禁止】**（如实拒；到 设置→权限（四档）把 `host.exec` 改成「自动」或「每次问」就可用）；★ 跑完**可对账**（时刻/命令/退出码/耗时/谁批的）。",
    )

    /**
     * ★★ 跨域引导（作者 20:02）：沙盒里想直接动手机 ⇒ **必须失败** + 指回 `host_*`。
     *   判据：看每条命令的**首词**（剥掉路径/VAR=/sudo 等前缀）是不是 Android 宿主域命令。
     *   ⚠️ 这是**应用层的一道闸**（给模型纠方向），**不是**结构屏障 —— 结构屏障是“沙盒只有自己的文件系统视图”。
     */
    private val HOST_DOMAIN_CMDS = setOf(
        "pm", "am", "cmd", "settings", "svc", "wm", "screencap", "screenrecord",
        "uiautomator", "appops", "dumpsys", "monkey", "getprop", "setprop",
        "device_config", "content", "logcat", "input",
    )

    private fun firstTokens(cmd: String): List<String> =
        cmd.split(Regex("[;\n|&()]+")).map { it.trim() }.filter { it.isNotEmpty() }.map { seg ->
            val parts = seg.split(Regex("\\s+"))
            var i = 0
            while (i < parts.size && (parts[i].contains('=') ||
                        parts[i] in setOf("sudo", "env", "exec", "time", "nice", "nohup"))) i++
            if (i >= parts.size) "" else parts[i].substringAfterLast('/')
        }.filter { it.isNotEmpty() }

    private fun hostDomainHit(cmd: String): String? = firstTokens(cmd).firstOrNull { it in HOST_DOMAIN_CMDS }

    /**
     * ★★ 乙-4：通用口名（`host.exec` / 旧名 `host.PHONE_ROOT_EXEC`）—— **永不进沙盒**。
     *   沙盒里发它 ⇒ 跨域拒（沙盒只能发**语义化动作** host_* 那几条）。
     */
    private val HOST_EXEC_NAMES = setOf("host.exec", "host.PHONE_ROOT_EXEC")

    /** ★ 域标记：沙盒域执行结果一律附这句（别让模型以为改了手机 ✗） */
    private const val SANDBOX_FOOTER =
        "\n【域=沙盒】以上命令在**沙盒**里执行 —— 只影响沙盒（rootfs 随包、坏了重解包），**未改手机** ✗。" +
            "要动手机请用宿主域动作 host_*（由 App 按动作类型挑档：管理员→su→adb→app）。"

    /** 沙盒里的【手机侧】挂载点（只读）—— 改它 = 直接改手机 */
    private const val PHONE_MOUNT = "/mnt/phone"

    /** 写不进去的判据（内核报错原文） */
    private val RO_MARKERS = listOf("Read-only file system", "EROFS", "read-only file system")

    /** 命令是不是“想写” */
    private fun looksLikeWrite(cmd: String): Boolean =
        Regex("(^|[^>])>>?[^>]|\\b(rm|mv|cp|mkdir|rmdir|touch|chmod|chown|dd|truncate|ln)\\b|\\bsed\\s+-i\\b|\\btee\\b")
            .containsMatchIn(cmd)

    /**
     * ★★ r172 · 验收③：沙盒里**写不进去** ⇒ 报错要说清“**请用 host.***” ✗
     *   口径：`/mnt/phone/…` 是【手机侧】目录，**只读挂载**（沙盒里不存在可写挂载 ✗）
     *   ⇒ 碰到它就附一句可读引导（“该动作属于宿主域”）—— 与跨域闸同一口径，不靠模型自觉。
     */
    private fun sandboxPhoneWriteHint(cmd: String, out: String): String {
        if (!cmd.contains(PHONE_MOUNT)) return ""
        val roHit = RO_MARKERS.any { out.contains(it) }
        if (!roHit && !looksLikeWrite(cmd)) return ""
        return "\n★ 写不进去：`$PHONE_MOUNT/…` 下面**不是沙盒的东西** ✗ —— 是【手机上的真文件】" +
            "（**只读挂载**：沙盒里没有可写挂载）⇒ 在沙盒里改/删不了。\n" +
            "  要改手机文件 ⇒ 请用**宿主域动作** `host_write_file` / `host_delete_file`（受许可管，默认关；" +
            "要读用 `host_read_file`，或在设置里把该目录授权给沙盒**只读**）。"
    }

    /** 记忆工具 —— ★ 不需要特权，三档都注册（判据来自未完成总览 B 组）*/
    private val MEMORY_TOOLS = listOf(
        "memory_write" to "写一条长期记忆（会自动去重：同一事实已存在 ⇒ 改为更新那条，不新增）。★ **默认私有**（不声明 scope ⇒ 只有当前人格看得见）；可选 scope=global / share:人格id逗号。★ 一条要短而独立（注入时每条按 200 token 定长截断）——写长了后半段会被截掉。",
        "memory_read" to "按 id 取**记忆全文**（索引/检索里只有短标题与摘要；要细节时调它，id 可从索引或 memory_search 拿到）。★ 只能读当前人格看得见的。",
        "memory_search" to "检索长期记忆（关键词/中文 bigram）。★ 只看「自己 owner 的 + 共享给我的 + 全局」。需要回忆“以前说过的…”时调它。",
        "memory_update" to "按 id **局部改**一条记忆的正文（★ 只能改**自己 owner** 的；★ 改就直接改正文，不要另写一条“补充”：那会变成记忆腐烂）",
        "memory_delete" to "按 id 删除一条记忆（★ 只能删**自己 owner** 的；过期/错了的）",
        "memory_share" to "把 `memory_write` 产生的**自己那一条**共享给别人格或全局（★ 单份存储：共享只给可见性，✗ 不复制；对方**只读**）。targets=global 或人格 id/名字逗号分隔。",
        "memory_unshare" to "取消共享（收回）：targets 填要撤的人格（留空 = 直接回私有）。",
        "memory_edit_source" to "编辑**共享来的**记忆的源（★ 改的就是那一份 ⇒ 所有共享对象看到的同步变；★ 会留痕）。自己的条目用 memory_update。",
    )

    /**
     * 当前档位下**能注册**的工具声明（给模型的 OpenAI 兼容 schema）
     * ★★ 子代理：带 `scope` ⇒ 清单**也按白名单过滤**（✗ 不让子代理看到自己用不了的 工具 ——
     *   否则它会白试、也可能照着清单里 `delegate` 去“再派生”）。`scope == null` ⇒ 与以前完全相同。
     */
    fun declarations(caps: Caps, scope: ToolScope? = null): JSONArray {
        val arr = JSONArray()
        // ★★ 2026-11-27：沙盒里"自己装的工具"（<rootfs>/usr/local/share/nephari/tools/<名>/tool.json）
        //   —— 用户装个包 + 丢张清单就是新工具，**不用重编 APK**；走的仍是同一条 ExecTool 通路
        //   ⇒ 不新增权限面（沙盒本来就 root、本来就能跑任意命令）。沙盒不可用 ⇒ 一个都不注册。
        if (caps.canExec) runCatching {
            val extra = SandboxTools.declarations()
            for (i in 0 until extra.length()) arr.put(extra.getJSONObject(i))
        }
        if (caps.canExec) {
            arr.put(fn(
                // ★ 分家：沙盒域 = `sandbox_exec`（不与宿主 exec 共用一条路）
                name = "sandbox_exec",
                desc = "【沙盒域】在${if (caps.sandbox == "chroot") "Debian chroot" else "proot 沙盒"}里执行一条 shell 命令并返回输出。" +
                    "★ 沙盒里是 root，但**有效范围只有沙盒自己的文件系统视图** ✗ —— 改动**只影响沙盒，不是改了手机** ✗；" +
                    "想动手机（pm/am/settings/dumpsys 等）请用 host_*（沙盒里跑它们**会失败**）。" +
                    // ★ 虫 C（2026-09-25）：**不许背台词** —— 旧文案写死"有 python3/apt 等" ✗，
                    //   可旧资产的沙盒里真没有 python3 ⇒ 直接骗到模型（作者 10:43 的截图就是这一条）
                    "沙盒是 Debian（apt 一般有；**python3 / curl / git / jq 到底有没有，用 sandbox_status 实测**，别假定 ✓）。" +
                    // ★ r187：awk 方言标注（免得模型写出用 gawk 扩展的脚本）
                    "★ 里面 **awk 是 `mawk 1.3.4`**（✗ 没有 gawk 扩展：`gensub()` / `asort()` 等都不支持）—— 写文本处理脚本别用 gawk 语法。" +
                    "**不是** Android 系统。硬超时 30s。" +
                    // ★★ r322：超长输出不再砍掉 —— 落盘后靠 tool_output_read 翻页（先在描述里说一声，免得模型以为读不到）
                    "★ 输出超过 8000 字时：**完整内容会落盘**（返回里给 id），要接着看就用 `tool_output_read` 翻页读。",
                props = JSONObject().apply {
                    put("cmd", JSONObject().apply { put("type", "string"); put("description", "要执行的 shell 命令") })
                },
                required = arrayOf("cmd"),
            ))
        }
        // ★★ 子代理（delegate）—— **只给主模型**（子代理自己拿不到：scope.allowDelegate=false 会在 runTool 被拒）
        //   ★ 判据：它要真能干活 ⇒ 至少得有执行能力（caps.canExec）；没有 ⇒ 干脆不注册给模型
        //   ★★ 2026-12-04：**改成异步** —— 派出去立刻返回 taskId，跑完自动回报/唤醒主模型；
        //      所以配套两个只作用于本会话的查询/取消工具（一起注册、一起隐藏）
        if (caps.canExec) {
            arr.put(fn(
                name = "delegate",
                desc = "**后台**派一个子代理独立完成一项任务 —— 立刻返回 taskId（不等结果）。" +
                    "它看不到你的记忆和世界书，只能读你列出的路径。适合查资料、读指定的文件。" +
                    "★ 子代理**不能派生**（只有一层）；★ 它看不到你的上下文 ⇒ task 要写全；" +
                    "★ 跑完会**自动通知你**（主会话空闲时会唤醒你处理结果）⇒ 派完先干别的，别反复查；" +
                    "★ 同一个任务 3 分钟内重复派会被拒（要先 delegate_cancel 再重派）。",
                props = JSONObject().apply {
                    put("task", JSONObject().apply {
                        put("type", "string")
                        put("description", "要子代理做的**一件事**（self-contained：它看不到你的对话历史）")
                    })
                    put("tools", JSONObject().apply {
                        put("type", "array")
                        put("items", JSONObject().apply { put("type", "string") })
                        put("description", "可选：要给它哪些工具（**只认 web_search / web_visit / host_read_file / image_gen / video_gen**；其余一律剔除）。留空 = 给全部允许集；★ host_read_file 另要满足：readablePaths 落在用户挂载清单内、且当前档位有系统工具权限")
                    })
                    put("readablePaths", JSONObject().apply {
                        put("type", "array")
                        put("items", JSONObject().apply { put("type", "string") })
                        put("description", "可选：它**只能读**这些绝对路径（必须是用户「设置→文件管理（挂载）」清单里的目录或其子目录，不在清单内的丢弃；一条合法路径都没有 ⇒ 不会给 host_read_file）")
                    })
                },
                required = arrayOf("task"),
            ))
            arr.put(fn(
                name = "delegate_status",
                desc = "查本会话的子任务：**不传参** = 列出全部（状态 + 一句话摘要，最近 20 条）；" +
                    "**传 taskId** = 单个任务详情（摘要 / 未解决 / 产物 / 用了哪些工具 / 耗时）。" +
                    "★ 只看得到**本会话**派出的任务（别的会话的查不到）；★ 结果已自动通知过的不必再查。",
                props = JSONObject().apply {
                    put("taskId", JSONObject().apply {
                        put("type", "string")
                        put("description", "可选：要查哪个子任务（`sub-…`）；留空 = 列出本会话全部")
                    })
                },
                required = arrayOf(),
            ))
            arr.put(fn(
                name = "delegate_cancel",
                desc = "取消一个还在跑/排队中的子任务：**排队的**直接作废（没花钱）；**正在跑的**当场 abort 那次请求。" +
                    "★ 只作用于**本会话**的任务；已结束的任务不接受取消（如实说已经结束）。",
                props = JSONObject().apply {
                    put("taskId", JSONObject().apply {
                        put("type", "string")
                        put("description", "要取消的子任务 id（`sub-…`，从 delegate 的返回或 delegate_status 拿）")
                    })
                },
                required = arrayOf("taskId"),
            ))
        }
        arr.put(fn(
            name = "sandbox_status",
            desc = "报告【两个域】的现状：沙盒域（沙盒可用否 / 里不里是 root / 有效范围=沙盒视图）" +
                "＋宿主域（四档 su/管理员/adb/app：放行否、可用否、当前实际用哪档）以及 caps 能力矩阵。",
            props = JSONObject(),
            required = arrayOf(),
        ))
        // ★ B1/B2 第一步（2026-09-25）：usage 记账**读取**入口 —— 三档都注册（不需要特权）
        arr.put(fn(
            name = "usage",
            desc = "查 token 记账。arg 传 24h（近24h聚合）或 recent（最近明细）。" +
                "★ 口径：看「本轮新增(全价)」的**绝对量** —— 别拿命中率百分比当指标（它会随会话变长自动变好 ✗）",
            props = JSONObject().apply {
                put("arg", JSONObject().apply {
                    put("type", "string")
                    put("description", "24h 或 recent（可省略，默认 recent）")
                })
            },
            required = arrayOf(),
        ))
        // ★ 手动压缩入口（2026-09-25 11:35 作者要的）：用户说“压缩一下 / 压缩历史”时才调 ✓
        //   三档都注册（不需特权 ✓）；★ 不是删历史 —— 只是从此不再随轮发送（原文还在 ✓）
        arr.put(fn(
            name = "compress_history",
            desc = "★ **手动**压缩本会话的早前历史：把它们折叠成摘要（保留最近几轮原文）。" +
                "★ 只有用户**明确要求压缩**时才调它 ✗（别自作主张）。" +
                "★ 不是删历史 —— 原文还在、界面上翻得到，只是不再随每轮发送。" +
                "arg 传 off（或 取消/恢复）则**撤销**压缩，回到全量发送。",
            props = JSONObject().apply {
                put("arg", JSONObject().apply {
                    put("type", "string")
                    put("description", "留空=压缩；off/取消/恢复=撤销")
                })
            },
            required = arrayOf(),
        ))
        // ★★ 2026-12-04：**生图**（`image_gen`）—— 与档位无关（不需特权，但会**花钱 + 把提示词发给第三方**）
        //   ⇒ 三档都注册；没配生图岗位 / 当日超额 ⇒ 调用时**如实拒**（见 [runImageGen]）。
        //   ★ 子代理默认**不给**（见 SUBAGENT_TOOLS）；父会话显式申请才给（SUBAGENT_REQUESTABLE）
        arr.put(fn(
            name = "image_gen",
            desc = "【生图】用「设置 → 模型 → 生图模型」里配的那个模型把文字画成一张图。" +
                "★ **提示词会发送给第三方图像供应商**（只发生成所需的那一段，✗ 不整段对话外发）。" +
                "★ 每次只出 1 张；**每天有张数上限**（默认 20，设置里可改），到上限会如实拒绝。" +
                "★ **尺寸怎么传**：xAI/Grok 用 `ratio`（如 16:9 / 1:1 / 9:16）；OpenAI 兼容家用 `size`（如 1024x1024）。" +
                "传错了不会假装成功 —— 供应商 400 点名哪个字段不认，就去掉那个字段重发（最多 2 个）。" +
                "★ 失败**不重试、不伪造图**（供应商报错原文会告诉你）。落盘类型按真实 mime/文件头定（jpeg 就存 .jpg，不谎报 png）。" +
                "生好了在聊天里直接显示图片。",
            props = JSONObject().apply {
                put("prompt", JSONObject().apply {
                    put("type", "string")
                    put("description", "要画什么（提示词；写清主题/风格/构图，例「雨夜的旧书店，暖黄灯光，胶片质感」）")
                })
                put("size", JSONObject().apply {
                    put("type", "string")
                    put("description", "可选：尺寸 —— **OpenAI 兼容家用**，如 1024x1024 / 512x512。" +
                        "xAI/Grok 不认它（会 400「Argument not supported: size」）⇒ 那边用 ratio")
                })
                put("ratio", JSONObject().apply {
                    put("type", "string")
                    put("description", "可选：画面比例 —— **xAI/Grok 家用**，如 16:9 / 1:1 / 9:16（发到请求体是 aspect_ratio）。" +
                        "OpenAI 兼容家一般不认（传了会被回退掉）；两者都不传就不带，让供应商用默认")
                })
                put("note", JSONObject().apply {
                    put("type", "string")
                    put("description", "可选：一句话说明（会写进返回给模型的那段说明里，方便它回给你）")
                })
            },
            required = arrayOf("prompt"),
        ))
        // ★★ 2026-12-05：**生视频**（video_gen）—— 与生图同一套花钱纪律，但协议是**异步任务**（提交→轮询）
        //   ⇒ 三档都注册；没配视频岗位 / 当日超额 / 轮询超时 ⇒ 调用时**如实拒**（见 runVideoGen）
        arr.put(fn(
            name = "video_gen",
            desc = "【生视频】用「设置 → 媒体 → 视频模型」里配的那个模型把文字生成一支短视频。" +
                "★ 接口规范按连接的 Base URL 自动识别（火山方舟 Seedance / 阿里百炼 Wan / 智谱 CogVideoX / MiniMax / Vidu / 可灵 / xAI / 通用），也能在媒体页手动指定。" +
                "★ **异步任务**：先提交拿 request_id，再轮询到 done 才下载；通常几十秒、最长等 3 分钟（超时会如实报，**别重复提交**——会再花钱）。" +
                "★ **提示词会发送给第三方视频供应商**（只发生成所需那一段，✗ 不整段对话外发）。" +
                "★ 每次只出 1 支；**每天有上限**（默认 5，设置里可改），到上限会如实拒绝；失败**不重试、不伪造**。" +
                "★ 参数按各家兼容性给：ratio（16:9 / 9:16 / 1:1）、duration（秒）、resolution（720p/1080p）；" +
                "供应商 400 点名不认哪个字段，就去掉那个字段重发（最多 2 个）。" +
                "生好了在聊天里直接能播（点开播放器）。",
            props = JSONObject().apply {
                put("prompt", JSONObject().apply {
                    put("type", "string")
                    put("description", "要生成什么（画面 + 动作 + 镜头感；例「雨夜霓虹街道，镜头缓慢前推，电影感」）")
                })
                put("duration", JSONObject().apply {
                    put("type", "integer")
                    put("description", "可选：时长（秒，默认 6）。供应商只认自家档位（5/8/10 等）⇒ 不认会被参数回退去掉")
                })
                put("ratio", JSONObject().apply {
                    put("type", "string")
                    put("description", "可选：画面比例，如 16:9 / 9:16 / 1:1（发到请求体是 aspect_ratio；不传就用供应商默认）")
                })
                put("resolution", JSONObject().apply {
                    put("type", "string")
                    put("description", "可选：清晰度档位，如 480p / 720p / 1080p（有的家按它计价，没把握就别传）")
                })
                put("note", JSONObject().apply {
                    put("type", "string")
                    put("description", "可选：一句话说明（会写进返回给模型的那段说明里）")
                })
            },
            required = arrayOf("prompt"),
        ))
        // ★★ 2026-12-05：**人格级开关** —— 这个人格关掉联网搜索 ⇒ 连清单都不注册（✗ 不让模型看见再拒绝）
        val personaId = runCatching { top.nephari.data.PersonaStore.activeId() }.getOrDefault(0L)
        val webOk = runCatching { top.nephari.Prefs.personaFlag(personaId, "websearch") }.getOrDefault(true)
        val mcpOk = runCatching { top.nephari.Prefs.personaFlag(personaId, "mcp") }.getOrDefault(true)
        // ★★ 2026-12-06：**人格级「允许操作手机」** —— 关着 ⇒ `host_*` / `ui_*` 两组都不注册
        //   ★ 默认口径：角色卡人格没设过 = 关（见 [deviceAllowed]）；沙盒 / 本地 / 记忆 / 历史一律不受影响
        val devOk = runCatching { deviceAllowed(personaId) }.getOrDefault(true)
        // ★ G4：联网搜索（★ ③ 2026-09-25：**用设置里选中的那一家**；**未选中则不可用**）
        if (webOk) arr.put(fn(
            name = "web_search",
            desc = "联网搜索。★ **用设置里选中的那一家**（单选 —— 在 设置 → 搜索 里选一家）；" +
                "★ **未选中则不可用**（会明确告诉你怎么启用，**不会自己挑一家**）。" +
                "结果带 url 引用；结果数量取设置里的「结果数量」。",
            props = JSONObject().apply {
                put("query", JSONObject().apply { put("type", "string"); put("description", "查询词") })
            },
            required = arrayOf("query"),
        ))
        // ★★ 2026-12-06：读网页正文（同一「联网」分组 —— 受 caps 与人格级联网开关约束，和 web_search 同开同关）
        if (webOk) arr.put(fn(
            name = "web_visit",
            desc = "读网页正文。★ **先用 `web_search` 找到链接，再用它读正文**（搜索结果只有标题和摘要，正文得靠它）。" +
                "抓取后自动去脚本/样式/标签、抽成纯文本；正文超长会把完整内容落盘，用 `tool_output_read` 翻页读。" +
                "★ 只读正文：**不带登录态、不执行 JS** —— 动态渲染的页面（内容靠脚本拼）可能抽不到东西。" +
                "只认 http:// 和 https://；PDF / 图片 / 音视频会明确告诉你读不了。",
            props = JSONObject().apply {
                put("url", JSONObject().apply {
                    put("type", "string")
                    put("description", "要读的网页地址（完整链接，只认 http:// 和 https://）")
                })
                put("max_chars", JSONObject().apply {
                    put("type", "integer")
                    put("description", "可选：正文最多返回多少字（默认 8000，范围 1000–40000）；超了完整内容会落盘，用 tool_output_read 翻页读")
                })
            },
            required = arrayOf("url"),
        ))
        if (caps.systemTools && devOk) {
            HOST_TOOLS.forEach { (n, d) ->
                arr.put(fn(
                    name = n,
                    desc = "$d（★ 宿主面 Android 命令，不在沙盒内执行）",
                    props = JSONObject().apply {
                        put("arg", JSONObject().apply { put("type", "string"); put("description", "该命令的参数原文") })
                    },
                    required = arrayOf("arg"),
                ))
            }
            // ★★ r172：文件进出口三件套（读 / 写 / 删）—— 用**各自的真参数**（path [+ content]），
            //   不用笼统的 arg（写文件需 path + content 两个，且 content 里可能有换行/引号）
            //   描述一律**如实**：哪档能做 / 哪档做不到都写明（做不到就明说 ✗）
            arr.put(fn(
                name = "host_read_file",
                desc = "【宿主域】读手机上的一个文件并返回内容（操作类：su → adb）。" +
                    "★ 大小上限 64 KiB（超出只回前段 + 报总大小）；★ **二进制 ⇒ 只给摘要**（不把二进制塞进上下文 ✗）。" +
                    "★ 读【受保护目录】（如 /data/misc/adb）**只有 su 档做得到** ✗（管理员 ✗ 没文件 API / adb ✗ / app ✗）。" +
                    "★ 危险动作 ⇒ **默认关**（设置→权限（四档）里开）。只读手机文件用这个（或用沙盒只读挂载）。",
                props = JSONObject().apply {
                    put("path", JSONObject().apply { put("type", "string"); put("description", "手机侧绝对路径，如 /sdcard/Download/a.txt") })
                },
                required = arrayOf("path"),
            ))
            arr.put(fn(
                name = "host_write_file",
                desc = "【宿主域】往手机写一个文件（覆盖）（操作类：su → adb）。" +
                    "★ 哪档能做：**su ✓ / adb ✓（普通文件）/ 管理员 ✗（没文件 API）/ app ✗**。" +
                    "★ 单次上限 32 KiB。★ **危险动作 ⇒ 默认关**（设置→权限（四档）里开）。" +
                    "★ 写的是【手机上的真文件】（沙盒重解也回不来）。要写沙盒自己的文件请用 sandbox_exec。",
                props = JSONObject().apply {
                    put("path", JSONObject().apply { put("type", "string"); put("description", "手机侧绝对路径") })
                    put("content", JSONObject().apply { put("type", "string"); put("description", "文件文本内容（≤32 KiB）") })
                },
                required = arrayOf("path", "content"),
            ))
            arr.put(fn(
                name = "host_delete_file",
                desc = "【宿主域】删手机上的一个文件（操作类：su → adb；**管理员 ✗ / app ✗**）。" +
                    "★ **危险动作 ⇒ 默认关**（设置→权限（四档）里开）。★ 只删**文件**（是目录会明说拒绝 ✗）；" +
                    "删了就真没了（沙盒重解也回不来）。",
                props = JSONObject().apply {
                    put("path", JSONObject().apply { put("type", "string"); put("description", "手机侧绝对路径") })
                },
                required = arrayOf("path"),
            ))
        }
        // ★★ r322：读**工具自己落盘的大输出** —— 与档位无关（只读 App 私有目录 `filesDir/toolout/`，
        //   和 `memory_*` 一样不需要任何权限档），所以**不在** `caps.systemTools` 那块里
        //   ★ 与 `host_read_file` 不是一回事：那个读【手机上的用户文件】，这个只读**工具自己产生的**临时输出 ✗ 别混
        arr.put(fn(
            name = "tool_output_read",
            desc = "读【工具自己落盘的大输出】。只在收到「完整内容已存为 #xxx」这类提示后才用它 —— " +
                "`sandbox_exec` 等工具的输出超长时，完整内容会存成一份文件，这里按行翻页读。" +
                "★ 传 id（提示里的那个文件名）；offset = 起始行（0 起算，默认 0）；lines = 一次读多少行（默认 " +
                "${ToolOutputs.DEFAULT_READ_LINES}，最多 2000）。返回第一行会告诉你「第几–几行 / 共几行」，" +
                "末尾还有剩会提示下一次的 offset。★ **不要**用它读用户文件（那是 `host_read_file`）；" +
                "文件只保留最近 ${ToolOutputs.KEEP_FILES} 个，太旧的可能已被清理。",
            props = JSONObject().apply {
                put("id", JSONObject().apply {
                    put("type", "string"); put("description", "落盘输出的文件名（提示里 # 后面那串）")
                })
                put("offset", JSONObject().apply {
                    put("type", "integer"); put("description", "可选：起始行号（0 起算，默认 0）")
                })
                put("lines", JSONObject().apply {
                    put("type", "integer"); put("description", "可选：这次读多少行（默认 ${ToolOutputs.DEFAULT_READ_LINES}，最多 2000）")
                })
            },
            required = arrayOf("id"),
        ))
        // ★★ r175：`ui` 动作域（眼睛和手）—— **三档都注册**（无障碍不需特权；不影响档位）
        //   链：无障碍 → su → adb → 如实说没权限；★ 乙-4：许可 = 许可表里 `ui_actions`（★ 默认**每次问**）
        // ★★ 2026-12-06：**人格级「允许操作手机」闸** —— 关着就不注册（角色卡默认不给）
        if (devOk) {
            arr.put(fn(
                name = "ui_dump",
                desc = "【ui 域 · 眼睛】读当前窗口的界面节点树（文本/描述/资源 id/可点/可滚/坐标）。" +
                    "执行器链：**无障碍（最前，需用户已开）→ su → adb**；都没有 ⇒ 如实说没权限。" +
                    "★ 许可默认【每次问】：第一次会出内联确认卡，答一次「允许」⇒ 记住、以后不问；设「禁止」⇒ 拒。",
                props = JSONObject(), required = arrayOf(),
            ))
            arr.put(fn(
                name = "ui_click",
                desc = "【ui 域 · 手】点一下界面上的元素。arg = 选择器：text=登录 或 contains=登录 或 id=btn_login 或 desc=搜索 或 xy=540,1200。" +
                    "★ 执行器链：无障碍 → su → adb。★ 许可默认【每次问】（答一次「允许」⇒ 记住、以后不问）。",
                props = JSONObject().apply {
                    put("arg", JSONObject().apply { put("type", "string"); put("description", "选择器：text=… / contains=… / id=… / desc=… / xy=x,y") })
                },
                required = arrayOf("arg"),
            ))
            arr.put(fn(
                name = "ui_set_text",
                desc = "【ui 域 · 手】往一个输入框里输入文字。arg = 选择器，另一个参数 value = 要输入的文字。" +
                    "★ 执行器链：无障碍 → su → adb（★ 中文/非 ASCII 只有**无障碍**做得到；su/adb 的 `input text` 只吃 ASCII ⇒ 会如实报）。" +
                    "★ 许可默认【每次问】（答一次「允许」⇒ 记住、以后不问）。",
                props = JSONObject().apply {
                    put("arg", JSONObject().apply { put("type", "string"); put("description", "选择器：text=… / id=… / desc=… 等") })
                    put("value", JSONObject().apply { put("type", "string"); put("description", "要输入的文字") })
                },
                required = arrayOf("arg", "value"),
            ))
            arr.put(fn(
                name = "ui_gesture",
                desc = "【ui 域 · 手】手势：滑动 / 长按 / 点坐标。arg 例：swipe 100,1800,100,600 400 ／ long 540,1200 800 ／ tap 540,1200。" +
                    "★ 执行器链：无障碍 → su → adb。★ 许可默认【每次问】（答一次「允许」⇒ 记住、以后不问）。",
                props = JSONObject().apply {
                    put("arg", JSONObject().apply { put("type", "string"); put("description", "swipe x1,y1,x2,y2 [ms] | long x,y [ms] | tap x,y") })
                },
                required = arrayOf("arg"),
            ))
            arr.put(fn(
                name = "ui_scroll",
                desc = "【ui 域 · 手】滚动当前界面。arg = forward（向下/前）或 backward（向上/后），可选跟一个选择器。" +
                    "★ 执行器链：无障碍 → su → adb。★ 许可默认【每次问】（答一次「允许」⇒ 记住、以后不问）。",
                props = JSONObject().apply {
                    put("arg", JSONObject().apply { put("type", "string"); put("description", "forward | backward（可接选择器）") })
                },
                required = arrayOf("arg"),
            ))
        }
        // ★★ r179：本地工具（`local` 域）—— 「本地工具」页的 6 项
        //   ★ r188（2026-09-27）：**JS 已落主线**（内置 QuickJS native ⇒ `local_js`，只做纯计算/JSON 变换，
        //     ✗ 不是隔离层；描述里写了“什么时候用 / 什么时候别用”）
        //   ★ 唯一闸：开关关着 ⇒ **不注册**（模型清单里没有它）+ **被调用时如实拒**（见 runTool）
        // ★★ r182：本地工具（`local` 域）—— 形态定稿：**只有一个域总闸**（`Prefs.localDomainOn`，默认开）
        //   总闸关 ⇒ **一个都不注册**（模型清单里没有它们）＋ 调用时如实拒（见 runTool）
        //   ✗ 不再有 per-tool 单独开关（r179 那 6 个已拆）—— 要权限/碰隐私的靠**系统权限本身**当闸
        if (top.nephari.Prefs.localDomainOn) LocalTool.entries.forEach { t ->
            // ★★ r279（A2）：`local_location` **默认关** —— 没开就不进模型清单
            if (t == LocalTool.LOCATION && !top.nephari.Prefs.locationToolOn) return@forEach
            // ★★ r288：`local_wifi` / `local_bluetooth` 同样**默认关** —— 没开就不进模型清单
            if (t == LocalTool.WIFI && !top.nephari.Prefs.wifiToolOn) return@forEach
            if (t == LocalTool.BLUETOOTH && !top.nephari.Prefs.bluetoothToolOn) return@forEach
            // ★★ r256：App 侧开关关着的功能组 ⇒ 该工具**不进模型清单**（与「域总闸」同一套语义）
            if (PermGate.staticOff(t)) return@forEach
            arr.put(fn(
                name = t.tool,
                desc = LocalTools.descFor(t),
                props = LocalTools.propsFor(t),
                required = LocalTools.requiredFor(t),
            ))
        }
        // ★★ r210（乙-19）：用户档案（`user_profile_get`）—— 与档位无关（档案是 App 自己的数据）；**只读**
        //   ⚠️ 工具名用下划线（★ OpenAI/DeepSeek 的 function name 只允许 `a-zA-Z0-9_-`，**不允许 `.`**）
        //     —— 设计稿写的是 `user_profile.get`，派发时**同时接受那个点号别名**（见 runTool）。
        arr.put(fn(
            name = "user_profile_get",
            desc = "读【用户档案】（★ 全局一份 · 所有人格共用 · **只读** —— 模型不能改，要改请让用户在 设置 → 用户档案 里改）。" +
                "内容 = 名字 / 称呼 / 简介 / 自定义键值条目（头像只报有没有）。" +
                "需要知道「用户是谁 / 该怎么称呼 / 用户的偏好/情况」时调它（一句话摘要已常驻在 system，这里是**全文**）。",
            props = JSONObject(),
            required = arrayOf(),
        ))
        // ★ 记忆工具：与档位无关（记忆是 App 自己的数据，不需要特权）
        arr.put(fn(
            name = "memory_write",
            desc = MEMORY_TOOLS[0].second,
            props = JSONObject().apply {
                put("content", JSONObject().apply { put("type", "string"); put("description", "一条独立的事实/偏好，写全句（例：示例用户不喜欢被叫“您”）") })
                put("tags", JSONObject().apply { put("type", "string"); put("description", "可选，逗号分隔") })
                // ★★ 2026-10-17（作者回执四①）：一行短标题 —— 关键词检索多一个锚点
                put("title", JSONObject().apply { put("type", "string"); put("description", "可选：一行短标题（≤24 字，如「模型池：DS 官方连接」）；留空自动取正文首句") })
                // ★★ 2026-10-17（作者）：让模型自己判断"这条重要不重要" —— 重要才设核心（常驻上下文）
                put("main", JSONObject().apply { put("type", "boolean"); put("description", "★ 重要/常驻：true = 核心层（每次都在上下文里，像人一直记得的东西）；日常琐事留 false，靠检索。默认 false") })
                // ★★ r202：默认私有；可显式声明可见范围
                put("scope", JSONObject().apply { put("type", "string"); put("description", "可选：private（默认）/ global / share:人格id逗号（如 share:2,3）") })
            },
            required = arrayOf("content"),
        ))
        arr.put(fn(
            name = "memory_read",
            desc = MEMORY_TOOLS.first { it.first == "memory_read" }.second,
            props = JSONObject().apply {
                put("id", JSONObject().apply { put("type", "integer"); put("description", "要读的那条记忆 id（索引里 - [id] 那个数）") })
                put("ids", JSONObject().apply { put("type", "string"); put("description", "可选：一次读多条，逗号分隔（最多 8 条）") })
            },
            required = arrayOf(),
        ))
        arr.put(fn(
            name = "memory_search",
            desc = MEMORY_TOOLS[1].second,
            props = JSONObject().apply {
                put("query", JSONObject().apply { put("type", "string"); put("description", "查询词") })
            },
            required = arrayOf("query"),
        ))
        // ★★ 2026-12-05：会话检索 —— 模型能按关键词找「哪次会话里说过」
        arr.put(fn(
            name = "history_search",
            desc = "按关键词在**过去的会话**里找（会话标题 + 对话正文）。★ 只搜当前人格的会话。" +
                "返回会话 id / 标题 / 时间 / 80 字命中片段（不给全文）——确定要看哪条后再用 history_read 拉内容。" +
                "要回忆“以前哪次聊过这个”时用它；长期事实用 memory_search。",
            props = JSONObject().apply {
                put("query", JSONObject().apply { put("type", "string"); put("description", "查询关键词") })
                put("limit", JSONObject().apply { put("type", "integer"); put("description", "最多几条（默认 5，上限 10）") })
                put("scope", JSONObject().apply {
                    put("type", "string")
                    put("description", "可选：mine（默认，只搜当前人格）/ all（跨人格——回结果会标出“来自谁”，引用时要说明）")
                })
            },
            required = arrayOf("query"),
        ))
        arr.put(fn(
            name = "history_read",
            desc = "读某条会话的内容（默认只能读当前人格的；跨人格要显式 scope=all）。mode：summary 取**会话小结**；" +
                "last:N 取最近 N 条（默认 last:12，上限 60）；around:<消息id> 取那条前后各 5 条。" +
                "每条正文最多给 400 字，工具调用/思考段不带。",
            props = JSONObject().apply {
                put("conv", JSONObject().apply { put("type", "integer"); put("description", "会话 id（从 history_search 结果里拿）") })
                put("mode", JSONObject().apply { put("type", "string"); put("description", "可选：last:12（默认）/ around:<消息id>") })
                put("scope", JSONObject().apply {
                    put("type", "string")
                    put("description", "可选：mine（默认）/ all（读其他人物格的会话——回结果会注明来自哪个人格）")
                })
            },
            required = arrayOf("conv"),
        ))
        arr.put(fn(
            name = "history_note",
            desc = "写/覆盖一条会话的整理（小结 + 检索关键词 + 标签）。不传 conv ⇒ 写当前会话。" +
                "★ 什么时候用：一场聊下来有了结论、或者用户说「记一下这个会话/整理一下」时，" +
                "把“谈了什么 → 结论 → 还没完的”压成一页纸（建议 120～300 字），并给 3～6 个关键词；" +
                "标签用短词（如 配置, 排障）。写完后 history_search 能按小结/关键词/标签命中它。" +
                "长期事实仍用 memory_write（那是贯穿所有会话的），这里是“这一场”的印象。",
            props = JSONObject().apply {
                put("conv", JSONObject().apply { put("type", "integer"); put("description", "可选：会话 id；不传 = 当前会话") })
                put("summary", JSONObject().apply { put("type", "string"); put("description", "小结正文：谈了什么 → 结论 → 没完的（建议 120～300 字）。只改关键词时可省略") })
                put("keywords", JSONObject().apply { put("type", "string"); put("description", "可选：3～6 个检索关键词，逗号分隔") })
                put("tags", JSONObject().apply { put("type", "string"); put("description", "可选：标签，逗号分隔（短词）") })
            },
            required = arrayOf(),
        ))
        arr.put(fn(
            name = "memory_update",
            desc = MEMORY_TOOLS[2].second,
            props = JSONObject().apply {
                put("id", JSONObject().apply { put("type", "integer"); put("description", "记忆 id（memory_search 返回里有）") })
                put("content", JSONObject().apply { put("type", "string"); put("description", "新的正文（就地替换）") })
                // ★★ 2026-10-17：改"重要程度" —— 升核心（常驻）/ 降为按需（靠检索）
                put("main", JSONObject().apply { put("type", "boolean"); put("description", "可选：true=升为核心（常驻上下文）；false=降为按需（靠检索）") })
            },
            required = arrayOf("id", "content"),
        ))
        arr.put(fn(
            name = "memory_delete",
            desc = MEMORY_TOOLS[3].second,
            props = JSONObject().apply {
                put("id", JSONObject().apply { put("type", "integer"); put("description", "记忆 id") })
            },
            required = arrayOf("id"),
        ))
        // ★★ r202（乙-11）：单条级共享三件
        arr.put(fn(
            name = "memory_share",
            desc = MEMORY_TOOLS[4].second,
            props = JSONObject().apply {
                put("id", JSONObject().apply { put("type", "integer"); put("description", "记忆 id") })
                put("targets", JSONObject().apply { put("type", "string"); put("description", "global 或 人格id/名字 逗号分隔") })
            },
            required = arrayOf("id", "targets"),
        ))
        arr.put(fn(
            name = "memory_unshare",
            desc = MEMORY_TOOLS[5].second,
            props = JSONObject().apply {
                put("id", JSONObject().apply { put("type", "integer"); put("description", "记忆 id") })
                put("targets", JSONObject().apply { put("type", "string"); put("description", "要撤的人格（留空=直接回私有）") })
            },
            required = arrayOf("id"),
        ))
        arr.put(fn(
            name = "memory_edit_source",
            desc = MEMORY_TOOLS[6].second,
            props = JSONObject().apply {
                put("id", JSONObject().apply { put("type", "integer"); put("description", "记忆 id") })
                put("content", JSONObject().apply { put("type", "string"); put("description", "改后的正文（改的就是那一份）") })
            },
            required = arrayOf("id", "content"),
        ))
        // ★★ r236（乙-47）：外部 MCP 服务器发现的工具（HTTP/SSE 型远程 MCP）
        //   声明来源 = 库里缓存的 tools/list（连接时落库）⇒ 模型轮里**不发网络请求**
        //   暴露名 = `mcp__<sid>__<tool>`（✗ 不伪装成本地工具；描述里明示「MCP 工具 · 来自服务器 X」）
        if (mcpOk) runCatching { McpTools.declarations() }.getOrNull()?.let { mcp ->
            for (i in 0 until mcp.length()) arr.put(mcp.getJSONObject(i))
        }
        // ★★ r293（P1 · 技能目录版）：`use_skill`（按需加载已启用技能；无可用技能 ⇒ 不注册）
        runCatching { SkillUse.declare()?.let { arr.put(it) } }
        // ★★ 子代理：**清单与闸同口径**（白名单之外的、以及 delegate，一律不进清单）
        if (scope != null) {
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val jo = arr.getJSONObject(i)
                val n = jo.optJSONObject("function")?.optString("name").orEmpty()
                if (n !in scope.allowed) continue
                if (n == "delegate" && !scope.allowDelegate) continue
                out.put(jo)
            }
            return out
        }
        return arr
    }

    /** 已注册工具名（派发时用它挡：没注册的名字一律拒） */
    fun names(caps: Caps): Set<String> = declarations(caps).let { a ->
        (0 until a.length()).map { a.getJSONObject(it).getJSONObject("function").getString("name") }.toSet()
    }

    /**
     * 统一入口：记忆工具吃**结构化 argsJson**；其余工具吃单字符串参数。
     * （AgentEngine 只需要调这一个）
     */
    fun runTool(
        name: String,
        argsJson: String?,
        caps: Caps,
        convId: Long = 0,
        scope: ToolScope? = null,
    ): String {
        // ★★ 子代理权限闸（第一道，**最先判**）：scope != null 才有闸；主对话（null）行为与以前完全一致
        //   ★ 口径：**不抛异常**，一律返回中文拒绝串（模型读得懂、日志查得到、UI 不会崩）
        //   ★ 2026-12-04：host_read_file **在这里再校验一次路径**（✗ 不能只靠 runDelegate 的声明过滤）
        //      —— 判据是纯函数 [scopeReject] / [PathScope]，单测可覆盖，不必碰 Context/Prefs。
        if (scope != null) {
            val p = if (name == "host_read_file") fsPath(argsJson).removePrefix("host:") else ""
            scopeReject(scope, name, p)?.let { return it }
        }
        // ★★ 2026-12-06：**人格级「允许操作手机」执行侧闸**（第二道）—— 光靠“不注册”不够：
        //   模型可能照旧名字调 ⇒ 必须在这里如实拒。口径与注册处共用 [deviceAllowed]（✗ 别写两套）。
        //   ★ 只管 `host_*` / `ui_*` 两组；沙盒 / 本地 / 记忆 / 历史 一律不过这道闸。
        if (isDeviceTool(name)) {
            val pid = runCatching { top.nephari.data.PersonaStore.activeId() }.getOrDefault(0L)
            if (!runCatching { deviceAllowed(pid) }.getOrDefault(true)) {
                return "工具不可用：$name —— 这个能力在当前人格下已关闭（设置 → 人格 → 允许操作手机）。" +
                    "★ 要操作手机：设置 → 人格 → 允许操作手机 → 打开这张人格的那把开关。" +
                    "★ 角色卡人格默认不给（沙盒里折腾不受影响）。"
            }
        }
        // ★★ 2026-11-27：沙盒用户工具（清单里发现的）—— 先拦一道，命中就走它
        if (caps.canExec) {
            runCatching { SandboxTools.find(name) }.getOrNull()?.let { d ->
                return SandboxTools.run(d, argsJson)
            }
        }
        // ★★ r182：本地工具域总闸关着 ⇒ **如实拒**（别拿档位当借口 —— 是「设置 → 本地工具」里那个总闸）
        val lt = LocalTool.byToolName(name)
        if (lt != null && !top.nephari.Prefs.localDomainOn) {
            return "工具不可用：$name —— 【设置 → 本地工具】里的**域总闸关着**（关掉 = 这批工具都不注册给模型，也拒调用）。" +
                "要启用：设置 → 本地工具 → 打开「本地工具」域总闸。★ 如实拒，不静默放行 ✗"
        }
        // ★★ r279（A2）：`local_location` **默认关** ⇒ 如实拒（✗ 不静默放行）
        if (lt == LocalTool.LOCATION && !top.nephari.Prefs.locationToolOn) {
            return "工具不可用：$name —— 【设置 → 本地工具】里的**「定位」开关默认是关的**（✗ 不后台/不常驻）。" +
                "要启用：设置 → 本地工具 → 打开「定位」。★ 如实拒，不静默放行 ✗"
        }
        // ★★ r288：`local_wifi` / `local_bluetooth` **默认关** ⇒ 如实拒（✗ 不静默放行）
        if (lt == LocalTool.WIFI && !top.nephari.Prefs.wifiToolOn) {
            return "工具不可用：$name —— 【设置 → 本地工具】里的**「WiFi 信息」开关默认是关的**（SSID 要定位权限·✗ 不后台）。" +
                "要启用：设置 → 本地工具 → 打开「WiFi 信息」。★ 如实拒，不静默放行 ✗"
        }
        if (lt == LocalTool.BLUETOOTH && !top.nephari.Prefs.bluetoothToolOn) {
            return "工具不可用：$name —— 【设置 → 本地工具】里的**「蓝牙」开关默认是关的**（✗ 不后台/✗ 不定时扫描）。" +
                "要启用：设置 → 本地工具 → 打开「蓝牙」。★ 如实拒，不静默放行 ✗"
        }
        // ★★ r256：权限声明页「App 侧开关」关着的功能组 ⇒ **如实拒**（别拿系统权限当借口）
        if (lt != null) PermGate.blockedTool(lt)?.let { return it }
        // ★★ r210（乙-19）：用户档案 —— 用户档案是 App 自己的数据（与档位无关）⇒ 在 names 判定**之前**拦；
        //   ★ 同时接受设计稿里的点号别名 `user_profile.get`（工具注册名用下划线，见 declarations 注释）
        if (name == "user_profile_get" || name == "user_profile.get") return top.nephari.data.UserProfileStore.fullText()
        // ★★ r293（P1）：技能目录版 —— `use_skill` 取技能正文 / 目录内链接文件
        if (name == "use_skill") return SkillUse.run(argsJson)
        // ★★ r322：`tool_output_read` —— 读**工具自己落盘的大输出**（[ToolOutputs]），与档位无关。
        //   放在 `names(caps)` 判定**之前**（和 user_profile_get / use_skill 同一档）：它不可用只因 App 目录拿不到，
        //   不因权限档 —— 子代理那边的闸在上面 `scopeReject` 已经拦过了。
        if (name == "tool_output_read") return runToolOutputRead(argsJson)
        if (name !in names(caps)) {
            return "工具不可用：$name（当前档位 ${caps.tier.label} 拿不到它 —— 它没有被注册）"
        }
        // ★★ 2026-12-06：读网页正文（url + max_chars 是真参数，走结构化解析；✗ 不能落到 extractArg 的单串口）
        if (name == "web_visit") return runWebVisit(argsJson)
        // ★★ r236（乙-47）：MCP 工具 —— 一律经 McpTools 派发（✗ 不旁路；失败/超时**明确提示**）
        // ★★ 子代理（delegate）：主模型专用（子代理来调 ⇒ 上面 scope 闸已挡住）
        //   ★★ 2026-12-04：异步化 —— delegate 立刻返回 taskId；状态/取消另两个工具（同样只给主模型）
        if (name == "delegate") return runDelegate(argsJson, caps, convId)
        if (name == "delegate_status") return runDelegateStatus(argsJson, convId)
        if (name == "delegate_cancel") return runDelegateCancel(argsJson, convId)
        // ★★ 2026-12-04：生图（三档都注册；闸在工具内部：岗位没配 / 当日超额 ⇒ 如实拒）
        if (name == "image_gen") return runImageGen(argsJson)
        // ★★ 2026-12-05：生视频（同样三档都注册；闸在工具内部）
        if (name == "video_gen") return runVideoGen(argsJson)
        if (name.startsWith("mcp__")) return McpTools.run(name, argsJson)
        if (name == "usage") {
            return when (extractArg(argsJson).trim().lowercase()) {
                "24h", "last24h", "agg", "聚合" -> top.nephari.data.UsageStore.last24h()
                else -> top.nephari.data.UsageStore.recent(20)
                    .joinToString("\n").ifBlank { "（还没有记账 —— usage_log 为空）" }
            }
        }
        if (name == "compress_history") {
            // ★ 手动压缩（2026-09-25 11:35）：用户说“压缩一下”走这里 ✓
            val a = extractArg(argsJson).trim().lowercase()
            return if (a == "off" || a == "undo" || a == "取消" || a == "恢复") {
                if (top.nephari.engine.HistoryCompressor.unforce(convId)) "已恢复：历史重新全量随轮发送 ✓"
                else "本来就没在压 ✓"
            } else {
                top.nephari.engine.HistoryCompressor.force(convId)
            }
        }
        // ★★ r179：本地工具（`local` 域）—— 一律经这里（唯一判口）派到 LocalTools
        if (LocalTool.byToolName(name) != null) return LocalTools.run(name, argsJson)
        if (name.startsWith("memory_")) return top.nephari.memory.MemoryTools.run(name, argsJson)
        // ★★ 2026-12-05：会话检索（history_search / history_read）—— 只看当前人格的会话
        if (name.startsWith("history_")) return HistoryTools.run(name, argsJson.orEmpty(), convId)
        // ★★ r172：文件三件套吃**各自的真参数**（path [+ content]）
        if (name == "host_read_file" || name == "host_write_file" || name == "host_delete_file")
            return runFs(name, argsJson, caps)
        // ★★ r175：ui 域（选择器 + value）⇒ 结构化参数
        if (name.startsWith("ui_")) return runUi(name, argsJson, caps)
        return run(name, extractArg(argsJson), caps)
    }

    /** 声明了可读路径、但 `tools` 里没点名 `host_read_file` ⇒ 只提醒、不暗中加能力 */
    private fun grantedNotAsked(grant: ReadableGrant, wantsRead: Boolean): Boolean =
        !wantsRead && grant.readable.isNotEmpty()

    /**
     * ★★ r322：`tool_output_read` —— 分页读 [ToolOutputs] 落在 `filesDir/toolout/` 的大输出。
     *   ★ 参数：`id`（必填，落盘文件名）/ `offset`（0 起算，默认 0）/ `lines`（默认 500，最多 2000）。
     *   ★ 文件名校验（禁 `/`、`..`、绝对路径）和路径穿越防护都在 [ToolOutputs.read] 里；这里只管取参数。
     *   ★ 拿不到 Context（App 未初始化）⇒ **如实说**，不猜路径、不假装读到了。
     */
    private fun runToolOutputRead(argsJson: String?): String {
        val o = try { JSONObject(argsJson ?: "{}") } catch (_: Exception) { JSONObject() }
        val id = o.optString("id").trim()
        if (id.isBlank()) return "缺少参数 id（提示里「完整内容已存为 #xxx」的那个 xxx）"
        val ctx = ExecTool.contextOrNull() ?: return "读取失败：App 上下文还没就绪（工具输出目录暂时不可用）"
        val offset = o.optInt("offset", 0)
        val lines = o.optInt("lines", ToolOutputs.DEFAULT_READ_LINES)
        return ToolOutputs.read(File(ctx.filesDir, ToolOutputs.DIR_NAME), id, offset, lines)
    }

    /**
     * ★★ 2026-12-06：`web_visit` 的参数解析 —— `url` 必填、`max_chars` 可选（默认 8000）。
     *   ★ 只是取参数；协议校验 / 抓取 / 抽正文 / 落盘都在 [WebVisit.run] 里（那边把异常全折成一句话）。
     */
    private fun runWebVisit(argsJson: String?): String {
        val o = try { JSONObject(argsJson ?: "{}") } catch (_: Exception) { JSONObject() }
        val url = o.optString("url").trim()
        if (url.isBlank()) return "缺少参数 url（要读的网页地址，例 https://example.com/news.html）"
        return WebVisit.run(ExecTool.contextOrNull(), url, o.optInt("max_chars", WebVisit.DEFAULT_CHARS))
    }

    /** 文件三件套的 path 参数（与 [runFs] 同口径：`path` 优先，缺了退回单字符串参数） */
    private fun fsPath(argsJson: String?): String {
        val o = try { JSONObject(argsJson ?: "{}") } catch (_: Exception) { JSONObject() }
        return o.optString("path").ifBlank { extractArg(argsJson) }.trim()
    }

    /** 从 tool_call 的 argsJson 里取单字符串参数（老那批工具的写法） */
    fun extractArg(argsJson: String?): String = try {
        val o = JSONObject(argsJson ?: "{}")
        when {
            o.has("cmd") -> o.optString("cmd")
            o.has("arg") -> o.optString("arg")
            o.has("query") -> o.optString("query")   // ★ G4：web_search
            o.has("text") -> o.optString("text")     // ★ r174：text_to_speech
            else -> argsJson ?: ""
        }
    } catch (_: Exception) { argsJson ?: "" }

    /**
     * ★ r170：路径类参数**必须标域**（`host:` 前缀）—— 别跨域裸传 ✗（沙盒的 /data ≠ 手机的 /data）。
     * `host_*` 工具的名字本身就属【宿主域】⇒ 这里替模型补上标识（空 ⇒ 空，让下游用默认）。
     */
    private fun hostTag(p: String): String {
        val t = p.trim()
        return when {
            t.isEmpty() -> ""
            t.startsWith("host:") -> t
            else -> "host:" + t
        }
    }

    /**
     * ★★ r172：文件三件套的派发 —— 一律经【唯一判口】`HostShell.runAction` ⇒ `TierRouter`
     *   （与 delete_file 同一条链；读 / 写 / 删 **口径统一**）。
     */
    private fun runFs(name: String, argsJson: String?, caps: Caps): String {
        val o = try { JSONObject(argsJson ?: "{}") } catch (_: Exception) { JSONObject() }
        val path = fsPath(argsJson)
        if (path.isBlank()) return "缺少参数 path（要操作的**手机侧**绝对路径，例 /sdcard/Download/a.txt）"
        return when (name) {
            "host_read_file" -> HostShell.runAction("host.fs.read", hostTag(path))
            "host_delete_file" -> HostShell.runAction("host.fs.delete", hostTag(path))
            else -> HostShell.runAction("host.fs.write", hostTag(path) + "\n" + o.optString("content"))
        }
    }


    // ==================== ★★ r175：ui 域（眼睛和手）====================
    //  工具参数 ⇒ `ui.*` payload（json）⇒ 走 HostShell→TierRouter（唯一判口）

    private fun runUi(name: String, argsJson: String?, caps: Caps): String {
        val o = try { JSONObject(argsJson ?: "{}") } catch (_: Exception) { JSONObject() }
        val arg = o.optString("arg").trim()
        val (action, payload) = when (name) {
            "ui_dump" -> "ui.dump" to "{}"
            "ui_click" -> "ui.click" to selectorJson(arg)
            "ui_set_text" -> "ui.setText" to JSONObject(selectorJson(arg)).put("value", o.optString("value", "")).toString()
            "ui_gesture" -> "ui.gesture" to gestureJson(arg)
            "ui_scroll" -> "ui.scroll" to scrollJson(arg)
            else -> "ui.dump" to "{}"
        }
        return HostShell.runAction(action, payload)
    }

    /** 选择器字符串 → JSON：`text=… / contains=… / id=… / desc=… / xy=x,y`（无前缀的 x,y 当坐标，其余当文本） */
    fun selectorJson(arg: String): String {
        val o = JSONObject()
        val a = arg.trim()
        if (a.isEmpty()) return o.toString()
        val first = a.split(Regex("\\s+"), limit = 2)[0]
        if (first.contains('=')) {
            val k = first.substringBefore('=').lowercase()
            val v = a.substringAfter('=').trim()
            when (k) {
                "text" -> o.put("text", v)
                "contains" -> o.put("contains", v)
                "id" -> o.put("id", v)
                "desc", "description" -> o.put("desc", v)
                "xy" -> xyJson(v)?.let { o.put("xy", it) }
                else -> o.put("text", v)
            }
        } else {
            val xy = xyJson(a)
            if (xy != null) o.put("xy", xy) else o.put("text", a)
        }
        return o.toString()
    }

    private fun xyJson(v: String): JSONArray? {
        val p = v.trim().split(',').map { it.trim() }
        val x = p.getOrNull(0)?.toIntOrNull() ?: return null
        val y = p.getOrNull(1)?.toIntOrNull() ?: return null
        return JSONArray().put(x).put(y)
    }

    /** `swipe x1,y1,x2,y2 [ms]` ／ `long x,y [ms]` ／ `tap x,y` */
    fun gestureJson(arg: String): String {
        val o = JSONObject()
        val parts = arg.trim().split(Regex("\\s+"))
        val op = parts.getOrNull(0)?.lowercase() ?: "swipe"
        val c = parts.getOrNull(1)?.split(',')?.map { it.trim() } ?: emptyList()
        fun i(idx: Int) = c.getOrNull(idx)?.toIntOrNull() ?: 0
        when {
            op == "tap" -> o.put("op", "tap").put("x", i(0)).put("y", i(1))
            op in setOf("long", "longpress", "long_press") -> {
                o.put("op", "long").put("x", i(0)).put("y", i(1))
                parts.getOrNull(2)?.toIntOrNull()?.let { o.put("ms", it) }
            }
            else -> {
                o.put("op", "swipe").put("x1", i(0)).put("y1", i(1)).put("x2", i(2)).put("y2", i(3))
                parts.getOrNull(2)?.toIntOrNull()?.let { o.put("ms", it) }
            }
        }
        return o.toString()
    }

    /** `forward [选择器]` ／ `backward [选择器]` */
    fun scrollJson(arg: String): String {
        val o = JSONObject()
        val parts = arg.trim().split(Regex("\\s+"), limit = 2)
        o.put("dir", parts.getOrNull(0)?.lowercase()?.ifBlank { "forward" } ?: "forward")
        val rest = parts.getOrNull(1)?.trim().orEmpty()
        if (rest.isNotEmpty()) {
            val sel = JSONObject(selectorJson(rest))
            sel.keys().forEach { k -> o.put(k, sel.get(k)) }
        }
        return o.toString()
    }

    /**
     * 派发。**只接受已注册的工具**（拿不到的能力 = 工具不存在，而不是"调了会报错"）。
     * @return 给模型看的工具结果文本
     */
    fun run(name: String, arg: String, caps: Caps): String {
        if (name !in names(caps)) {
            return "工具不可用：$name（当前档位 ${caps.tier.label} 拿不到它 —— 它没有被注册）"
        }
        return when (name) {
            "web_search" -> WebSearch.run(arg)   // ★ G4：搜索（★ ③ 单选题：只走设置里选中的那一家；未选中 ⇒ 明说未启用）
            "sandbox_exec" -> {
                // ★★ 乙-4：通用口 `host.exec` **永不进沙盒** —— 沙盒里发它 ⇒ 跨域拒（先于其它判定）
                val execHit = firstTokens(arg).firstOrNull { it in HOST_EXEC_NAMES }
                // ★★ 跨域引导（作者 20:02）：沙盒里想直接动手机 ⇒ **必须失败** + 指回 host_*
                val hit = hostDomainHit(arg)
                if (execHit != null) {
                    "跨域拒绝：`$execHit` 属【宿主域 · 通用口】（真·整机 root）—— ✗ 沙盒里**不许**发它。\n" +
                        "沙盒只能发**语义化动作**（host_* 具名动作）；需要通用口 ⇒ 由用户在**宿主侧**显式授权" +
                        "（设置→权限（四档）里的 host.exec），✗ 不经沙盒。"
                } else if (hit != null) {
                    "跨域拒绝：`$hit` 属于【宿主域】动作（改的是手机），沙盒里不该这么干 —— 且沙盒里做成了的也**只影响沙盒**。\n" +
                        "请改用宿主域语义动作（host_*）：host_settings_get / host_settings_put / host_app_start / " +
                        "host_app_stop / host_ui_dump / host_install / host_uninstall / host_hide / " +
                        "host_grant / host_revoke / host_camera / host_keyguard / host_screencap / " +
                        "host_input / host_dumpsys / host_read_file / host_write_file / host_delete_file / " +
                        "host_pkg_install / " +
                        "ui_dump / ui_click / ui_set_text / ui_gesture / ui_scroll" +
                        "（由 App 按动作类型挑档：管理员→su→adb→app）。"
                } else {
                    val r = ExecTool.run(arg)
                    buildString {
                        append("exit=").append(r.exitCode)
                        if (r.timedOut) append("（超时被杀）")
                        append('\n')
                        append(r.output)
                        append(sandboxPhoneWriteHint(arg, r.output))   // ★ 验收③：沙盒里写不进去 ⇒ 引导回 host.*
                        append(SANDBOX_FOOTER)      // ★ 沙盒动作：写清“只影响沙盒”
                    }
                }
            }
            "sandbox_status" -> buildString {
                append(caps.summary())
                append(" · ")
                append(when (caps.tier) {
                    ExecTier.ROOT -> "你是 root 档：沙盒内可跑 Debian（真 chroot），也能用宿主面命令"
                    ExecTier.ADB -> "你是 adb 档（uid 2000 shell）：能用 pm/am/settings 这批系统动作"
                    ExecTier.BARE -> "你是裸装档（App 自身 uid + proot）：沙盒里能跑 Debian，但拿不到 pm/am/settings"
                })
                // ★★ 虫 C（2026-09-25）：**别背台词 —— 真去探一遍**
                //   起因：旧文案说"有 python3"，而旧资产的沙盒里确实没有 ⇒ 模型被误导（作者截图）。
                //   判据：返回里必须有【实测】那一段（就一个 command -v，成本≈0 ✓）
                // ★★ 给模型的【权限框架】—— 作者批的「三句骨架 ＋ 两笔」（2026-09-26 20:17）
                append("\n【权限框架】")
                append("① AI 有 root 吗？⇒ **从来没有**（AI 本身从来不是 root，helper 才是）；")
                append("② 怎么让 root 干活？⇒ **靠 host.***（AI 举手 → App 转发 → helper 以 uid 0 执行 → 结果递回）；")
                append("③ 沙盒里能不能碰到手机？⇒ **靠物理隔离**。\n")
                append("· ★ 沙盒里的 root **只是沙盒的** —— 与手机的 root【是两个东西】（在沙盒里看到 id=0 别联想）。\n")
                append("· ★ 手机侧不说“权限”，说【可请求的动作】：")
                append("沙盒内：root（范围 = 沙盒文件系统）；手机：**没有 root** —— 只有一张 caps 表。\n")
                append("【沙盒域】sandbox_exec —— 里里是 ")
                append(if (caps.sandbox == "chroot") "root（真 chroot）" else "proot（App uid）")
                append("；有效范围 = **沙盒自己的文件系统视图**（沙盒的 /data ≠ 手机的 /data）；")
                append("改动**只影响沙盒**（rootfs 随包，坏了重解），**不是改了手机**。\n")
                append("【宿主域】host_* + 用户放行的档（su/管理员/adb/app）—— 真正**改手机**：\n")
                append("　"); append(top.nephari.tools.HostShell.currentLine()); append('\n')
                append("　能力以 caps 表**如实**为准（做不到就明说，不假装）。\n")
                append("\n【实测】沙盒里到底有什么：\n")
                append(
                    runCatching {
                        val r = ExecTool.run(
                            "echo -n 'python3：'; command -v python3 || echo 无; " +
                                "echo -n 'curl：'; command -v curl || echo 无; " +
                                "echo -n 'git：'; command -v git || echo 无; " +
                                "echo -n 'jq：'; command -v jq || echo 无; " +
                                "echo -n 'debian：'; cat /etc/debian_version 2>/dev/null || echo '?' ; " +
                                "ls /.stage2-done >/dev/null 2>&1 && echo 'stage2：已做 ✓' || echo 'stage2：没做 ✗（apt 装包可能会挂）'"
                        )
                        "exit=${r.exitCode}\n" + r.output
                    }.getOrElse { "探测失败：${it.message}（沙盒可能还没展开）" }
                )
            }
            // ★ 2026-09-26：宿主面一律走【语义化动作】⇒ 由 TierRouter 按“动作类型”挑档 + 逐档降级
            //   `ns key [value]` ⇒ `ns|key[|value]`（payload 约定，见 TierRouter.hostActions）
            "host_settings_get" -> HostShell.runAction("host.settings.get", arg.trim().split(Regex("\\s+"), limit = 2).joinToString("|"))
            "host_settings_put" -> HostShell.runAction("host.settings.put", arg.trim().split(Regex("\\s+"), limit = 3).joinToString("|"))
            "host_app_start" -> HostShell.runAction("host.app.start", arg.trim())
            "host_app_stop" -> HostShell.runAction("host.app.stop", arg.trim())
            "host_ui_dump" -> HostShell.runAction("host.ui.dump")
            // ★★ r170：caps 表动作 ⇒ 一律经【唯一判口】HostShell→TierRouter（按动作类型挑档 + 逐档降级）
            "host_install" -> HostShell.runAction("host.install", hostTag(arg))
            "host_pkg_install" -> HostShell.runAction("host.pkg.install", arg.trim())
            "host_uninstall" -> HostShell.runAction("host.uninstall", arg.trim())
            "host_hide" -> HostShell.runAction("host.hide", arg.trim().split(Regex("\\s+"), limit = 2).joinToString("|"))
            "host_grant" -> HostShell.runAction("host.grant", arg.trim().split(Regex("\\s+"), limit = 2).joinToString("|"))
            "host_revoke" -> HostShell.runAction("host.revoke", arg.trim().split(Regex("\\s+"), limit = 2).joinToString("|"))
            "host_camera" -> HostShell.runAction("host.camera", arg.trim())
            "host_keyguard" -> HostShell.runAction("host.keyguard", arg.trim())
            "host_screencap" -> HostShell.runAction("host.screencap", hostTag(arg))
            "host_input" -> HostShell.runAction("host.input", arg.trim())
            "host_dumpsys" -> HostShell.runAction("host.dumpsys", arg.trim())
            // ★★ r175：ui 域（眼睛和手）—— 一律走【唯一判口】（TierRouter 的 ui 链）
            "ui_dump", "ui_click", "ui_set_text", "ui_gesture", "ui_scroll" ->
                runUi(name, JSONObject().apply { put("arg", arg) }.toString(), caps)
            "host_phone_root_exec" -> HostShell.runAction("host.exec", arg.trim())
            // ★★ r172：文件三件套 → 走【唯一判口】（一般经 runFs 进来；这里兼顾直接以 arg=path 调用）
            "host_read_file", "host_write_file", "host_delete_file" ->
                runFs(name, JSONObject().apply { put("path", arg.trim()) }.toString(), caps)
            "host_fs_list" -> top.nephari.Prefs.mountLine() + "\n" + top.nephari.Prefs.sandboxVisibleLine()
            "sandbox_mount" -> {
                val p = arg.trim()
                if (top.nephari.Prefs.allowModelMount) {
                    top.nephari.Prefs.addMount(p, true)
                    "已挂：$p → /mnt/phone/${java.io.File(p.trimEnd('/')).name}（只读）✓\n" + top.nephari.Prefs.mountLine()
                } else {
                    top.nephari.Prefs.requestMount(p)
                    "★ A · 全权授权**关着** ⇒ 我不会自己挂 ✓ 已降级为【申请】：$p\n" +
                        "（要真挂：请用户在 设置→权限（四档）→ 文件进出口 里点同意，或打开 A）\n" + top.nephari.Prefs.mountLine()
                }
            }
            "host_fs_request" -> {
                // ★ 只登记“申请”，**不进清单**（清单只在设置页变）
                top.nephari.Prefs.requestMount(arg.trim())
                "已登记申请：${arg.trim()}\n★ 我不会自己加目录 ✓ —— 请用户在 设置→权限（四档）→ 文件进出口 里同意（同意后才由 App 带签下发）。\n" +
                    top.nephari.Prefs.mountLine()
            }
            else -> "工具不可用：$name"
        }
    }

    // ==================== ★★ 生图（image_gen）====================

    /**
     * 【生图】工具入口 —— 三道前置都**如实拒**（✗ 不假装成功）：
     *   ① `prompt` 空 ⇒ 拒（要画什么都不知道）
     *   ② 生图岗位没配 ⇒ 拒并**指去设置页**
     *   ③ 当日张数到上限 ⇒ 拒并**说清上限/已用**（配额在 [top.nephari.Prefs.genQuota]，自然日重置）
     *
     * 成功 ⇒ **一张计 1**（`genMarkUsed`）；失败**不计**；返回里带 markdown 图片块
     * `![生图](绝对路径)` —— `RichBody`/`ChatImage` 直接画（路径在 `filesDir/gen/`，白名单之内）。
     */
    private fun runImageGen(argsJson: String?): String {
        val o = try { JSONObject(argsJson ?: "{}") } catch (_: Exception) { JSONObject() }
        val prompt = o.optString("prompt").trim()
        if (prompt.isBlank()) {
            return "生图失败：缺少参数 prompt（要画什么）。例：image_gen(prompt=\"雨夜的旧书店，暖黄灯光\", ratio=\"16:9\")"
        }
        val size = o.optString("size").trim().ifBlank { null }
        // ★ 2026-12-06：没传 ratio 时用设置里的「默认画幅」兜底（空串 = 自动，不传 aspect_ratio）
        val ratio = o.optString("ratio").trim().ifBlank { top.nephari.Prefs.genAspect.trim() }.ifBlank { null }
        val note = o.optString("note").trim()

        val (target, why) = top.nephari.data.ImageGenClient.resolveTarget()
        if (target == null) return "生图不可用：$why"

        val q = top.nephari.Prefs.genQuota()
        if (!q.allowed) {
            return "生图被拦下：今天的张数已经用完（上限 ${q.limit} 张、已用 ${q.used} 张，**这一次没花钱**）。\n" +
                "要再画：把「设置 → 模型 → 生图模型」那行的「生图每日上限」调大，或等明天（自然日自动重置）。\n" +
                "★ 如实拒绝，不静默超额 ✗"
        }

        return when (val r = top.nephari.data.ImageGenClient.generate(prompt, size, target, ratio)) {
            is top.nephari.data.ImageGenClient.Result.Ok -> {
                top.nephari.Prefs.genMarkUsed()
                buildString {
                    append("已生成 1 张（今日 ").append(q.used + 1).append('/').append(q.limit).append(" 张）")
                    append(" · 模型 ").append(r.modelId)
                    append(" · 供应商 ").append(r.vendor).append('\n')
                    append("★ 提示词已发送给 ").append(r.vendor).append("（只发了这一句，没发对话）\n")
                    r.notices.forEach { append("· ").append(it).append('\n') }
                    val ext = r.file.extension.lowercase().ifBlank { "?" }
                    append("落盘：").append(r.file.absolutePath)
                    append("（.$ext · ").append(r.mime).append("）\n")
                    append("★ 图片类型按响应 mime_type + 文件头判定，**不是**一律 .png\n\n")
                    if (note.isNotBlank()) append(note).append('\n')
                    append("![生图](").append(r.file.absolutePath).append(')')
                }
            }
            is top.nephari.data.ImageGenClient.Result.Fail ->
                "生图失败（**没计数**）：${r.message}\n★ 如实报错，未重试、未伪造图 ✗"
        }
    }

    // ==================== ★★ 生视频（video_gen）====================

    /**
     * 【生视频】入口 —— 四道前置都**如实拒**：
     *   ① prompt 空 ② 视频岗位没配（指去「设置 → 媒体 → 视频模型」）
     *   ③ 当日条数到上限（配额在 [top.nephari.Prefs.videoQuota]）
     *   ④ 生成失败 / 轮询超时（带 request_id，**不自动重提** —— 会再花钱）
     *
     * 成功 ⇒ **一条计 1**；失败**不计**；返回里带 markdown `![视频](路径)`
     *   —— `RichBody` 按扩展名分流到 `VideoBlock`（能直接播），不是当图片画。
     * ★ 这是**长任务**（轮询最长 3 分钟）：会占着这次工具调用，别在同一个回合里连着调两次。
     */
    private fun runVideoGen(argsJson: String?): String {
        val o = try { JSONObject(argsJson ?: "{}") } catch (_: Exception) { JSONObject() }
        val prompt = o.optString("prompt").trim()
        if (prompt.isBlank()) {
            return "生视频失败：缺少参数 prompt（要生成什么）。例：video_gen(prompt=\"雨夜霓虹街道，镜头缓慢前推\", ratio=\"16:9\")"
        }
        val duration = o.optInt("duration", 0).takeIf { it > 0 }
        val ratio = o.optString("ratio").trim().ifBlank { null }
        val resolution = o.optString("resolution").trim().ifBlank { null }
        val note = o.optString("note").trim()

        val (target, why) = top.nephari.data.VideoGenClient.resolveTarget()
        if (target == null) return "生视频不可用：$why"

        val q = top.nephari.Prefs.videoQuota()
        if (!q.allowed) {
            return "生视频被拦下：今天的条数已经用完（上限 ${q.limit} 条、已用 ${q.used} 条，**这一次没花钱**）。\n" +
                "要再生成：把「设置 → 媒体 → 视频模型」那行的「生视频每日上限」调大，或等明天（自然日自动重置）。\n" +
                "★ 如实拒绝，不静默超额 ✗"
        }

        val started = System.currentTimeMillis()
        return when (val r = top.nephari.data.VideoGenClient.generate(prompt, duration, ratio, resolution, target)) {
            is top.nephari.data.VideoGenClient.Result.Ok -> {
                top.nephari.Prefs.videoMarkUsed()
                buildString {
                    append("已生成 1 支视频（今日 ").append(q.used + 1).append('/').append(q.limit).append(" 条）")
                    append(" · 模型 ").append(r.modelId)
                    append(" · 供应商 ").append(r.vendor).append('\n')
                    append("★ 提示词已发送给 ").append(r.vendor).append("（只发了这一句，没发对话）\n")
                    r.notices.forEach { append("· ").append(it).append('\n') }
                    append("落盘：").append(r.file.absolutePath)
                    append("（.").append(r.file.extension.lowercase().ifBlank { "?" }).append(" · ").append(r.mime).append("）\n")
                    append("★ 供应商给的是**临时地址**，视频已经下到本地 —— 那边过期也不影响\n\n")
                    if (note.isNotBlank()) append(note).append('\n')
                    append("![视频](").append(r.file.absolutePath).append(')')
                }
            }
            is top.nephari.data.VideoGenClient.Result.Fail -> {
                val cost = (System.currentTimeMillis() - started) / 1000
                "生视频失败（**没计数**，等了 ${cost} 秒）：${r.message}\n★ 如实报错，未重试、未伪造视频 ✗"
            }
        }
    }

    // ==================== ★★ 子代理（delegate）— 权限地基的兑现处 ====================
    //  口径（本期）：**只读 + 只搜**，不 exec、不调 memory_*、不 ui_*、不 mcp__*、不派生。
    //  ★★ 2026-12-04：**异步** —— runDelegate 只做校验 + 提交（[DelegateStore]），立刻返回 taskId；
    //     子会话在池线程里跑（并发上限 2），跑完落结果 ⇒ 主会话空闲时被**唤醒**处理。
    //     ⇒ 所以“授权说明”必须在**提交时刻**就说清楚（结果回来时上下文已经换了）

    /** 本期子代理**默认允许**的工具集（其余一律剔除；`host_read_file` 另过可读路径闸，见 ③） */
    internal val SUBAGENT_TOOLS = setOf("web_search", "web_visit")

    /**
     * 子代理**可申请**的工具集 = 默认集 + `host_read_file`（它还要过「用户挂载白名单」那道闸）
     * ＋ `image_gen` / `video_gen`（★ 2026-12-04/05：**默认不给**，父会话在 tools 里显式申请才给；
     *   与主助手**共用同一个每日配额** —— 配额在 `Prefs.genQuota()`，不随会话走）。
     */
    internal val SUBAGENT_REQUESTABLE = SUBAGENT_TOOLS + "host_read_file" + "image_gen" + "video_gen"

    /**
     * 子代理真正的「允许集」—— **纯函数**（单测直接打，不碰 Android/网络）：
     *   · `requested` 空 ⇒ 默认集 [SUBAGENT_TOOLS]（**不含 `image_gen`**）
     *   · 否则 = 申请里**在允许集内**的那几条（`image_gen` 显式申请才拿到）
     */
    internal fun subagentToolset(requested: List<String>): Set<String> =
        if (requested.isEmpty()) SUBAGENT_TOOLS.toSet()
        else requested.filter { it in SUBAGENT_REQUESTABLE }.toSet()

    /** 子代理首条 system（替掉人格那份）：只做一件事、看不到记忆/世界书、不得派生 */
    private val SUBAGENT_SYSTEM =
        "你是**子任务执行者**。你只做下面这一件事，做完就给结论。\n" +
            "· 你看不到主对话的历史、记忆和世界书 —— 任务描述就是你的全部上下文。\n" +
            "· 你只能用被授权的工具（清单里没的就不要试）；文件只能读被授权的路径。\n" +
            "· 你**不能再派生**子代理（没有 delegate 工具）。\n" +
            "· 输出格式：第一行 `摘要：` 写结论（直接给事实/答案，不成套）；没做完就把没解决的事写成 `未解决：…`。\n" +
            "· 不编造：查不到/读不到就如实说查不到，不要猜一个看起来合理的答案。"

    /**
     * ★★ 2026-12-04：**异步派活** —— 校验 → 提交到 [DelegateStore] → **立刻返回** taskId。
     *
     * 与同步版的区别只有三处（校验/权限/子会话构造全部沿用）：
     *   ① 子会话不在调用线程里跑，而是在 [DelegateStore] 的池线程里跑（并发上限 2，多的排队）；
     *   ② 返回值是「已开始」而不是结论（结论由 runner 落进 Store，再由主会话的唤醒链处理）；
     *   ③ 父会话的取消信号**照旧**接上（`scope.cancelSignal` ⇒ 子会话 `parentCancelled`），
     *      另外 runner 把「真断这次请求」填进 `Task.cancel` ⇒ `delegate_cancel` / 父会话停止都能立刻 abort。
     */
    private fun runDelegate(argsJson: String?, caps: Caps, convId: Long): String {
        val o = try { JSONObject(argsJson ?: "{}") } catch (_: Exception) { JSONObject() }
        val task = o.optString("task").trim()
        if (task.isBlank())
            return resultJson(
                "failed", "缺少参数 task（要子代理干的那件事）",
                unresolved = listOf("请重新调用 delegate 并给出 task"),
            )

        // ① 任务 ID：`sub-<毫秒>-<4 位十六进制>`（先造出来，好让 scope 里的 origin 一开始就是真的）
        val taskId = "sub-" + System.currentTimeMillis() + "-" +
            String.format("%04x", java.util.Random().nextInt(0x10000))

        // ② 白名单 = 传入 tools ∩ 子代理允许集（✗ sandbox_exec / host_exec / memory_* / ui_* / mcp__* 一律没）
        val requested = o.optJSONArray("tools")?.let { a ->
            (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotEmpty() }
        } ?: emptyList()
        val dropped = requested.filter { it !in SUBAGENT_REQUESTABLE }
        val allowedBase = subagentToolset(requested)
        if (allowedBase.isEmpty())
            return resultJson(
                "failed",
                "你申请的工具（${requested.joinToString("、")}）全部在子代理允许集之外 —— " +
                    "本期子代理只允许 ${SUBAGENT_REQUESTABLE.joinToString("、")}",
                unresolved = listOf("换成本期允许的工具再调，或不传 tools（默认给全部允许集）"),
                taskId = taskId,
                origin = "session=" + (if (convId > 0) "conv-$convId" else "direct") + " task=$taskId",
            )

        // ③ 可读路径：**必须是用户挂载白名单的子集**（设置→文件管理（挂载）里那份清单）
        //   ★ 2026-12-04：从「只查绝对路径」收紧为「合法根 = 挂载清单」；判断走纯函数 [grantReadable]
        //     （路径段边界 + 规范化 + `..` 逃逸，挂载清单为空 ⇒ 一律不合法）。
        val rawPaths = o.optJSONArray("readablePaths")?.let { a ->
            (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotEmpty() }
        } ?: emptyList()
        val grant = grantReadable(
            mountLines = top.nephari.Prefs.mountList(),   // ← 唯一碰 Prefs 的地方；纯逻辑本身不碰
            declared = rawPaths,
            systemTools = caps.systemTools,
        )
        val readable = grant.readable
        val badPaths = grant.badPaths
        // ★ 2026-12-04 助手改：**必须显式申请**才给 host_read_file（allowed 的语义只来自 tools，
        //   声明了 readablePaths ≠ 拿到了读文件能力；免得「多传了个路径」就悄悄多出一项能力）。
        val wantsRead = "host_read_file" in allowedBase
        val allowed = if (wantsRead && grant.openReadFile) allowedBase + "host_read_file" else allowedBase
        val askedButNotOpened = wantsRead && !grant.openReadFile
        val readableButNotAsked = grantedNotAsked(grant, wantsRead)

        val scope = ToolScope(
            allowed = allowed,
            allowDelegate = false,               // ✋ 子代理不得派生
            readablePaths = readable,
            sessionId = if (convId > 0) "conv-$convId" else "direct",
            taskId = taskId,
        )

        // ④ 授权说明（异步以后**只能现在说** —— 结果回来时模型已经换了下一轮上下文）
        val notes = StringBuilder()
        notes.append("工具=${allowed.joinToString("、")}")
        if (dropped.isNotEmpty()) notes.append(" · 已剔除=${dropped.joinToString("、")}")
        notes.append(" · 可读路径=${if (readable.isEmpty()) "无" else readable.joinToString("、")}")
        if (badPaths.isNotEmpty()) notes.append(" · 丢弃的路径=${badPaths.joinToString("、")}（不在用户挂载白名单内）")
        grant.denyReason?.let { notes.append(" · " + it) }
        if (askedButNotOpened) notes.append(" · 你申请了 host_read_file，但可读路径/档位不满足 ⇒ 本次没给")
        if (readableButNotAsked) notes.append(" · 可读路径已放行，但 tools 里没申请 host_read_file ⇒ 本次没给（要读文件请显式申请）")
        notes.append(" · 可读范围=用户挂载白名单（设置→文件管理（挂载））的子集")

        /** 子任务的实体（在池线程里跑；这里**不碰**任何调用线程的上下文） */
        fun runChild(t: DelegateStore.Task) {
            // 排队期间就被取消 ⇒ 一步都不跑（✗ 取消不该白花一次模型调用）
            if (t.state != DelegateStore.State.RUNNING) return

            // 子会话：不注入记忆/世界书、不解析 ASK（⇒ 不动 AskBus.currentConvId）、带 scope
            val sub = AgentSession(
                id = t.taskId,
                convId = 0,
                injectMemory = false,
                injectWorldInfo = false,
                allowAsk = false,
                scope = scope,
                parentCancelled = scope.cancelSignal,
            )
            // ★ 真断这次请求的能力交给仓（delegate_cancel / 父会话停止都走它 ⇒ abort，而不是等下一行）
            t.cancel = { sub.cancel() }
            if (t.state != DelegateStore.State.RUNNING) {
                t.cancel = {}
                return
            }
            // 首条 system 换成“子任务执行者”（人格/档案/技能那套不进子代理）
            sub.messages[0] = ChatMsg("system", SUBAGENT_SYSTEM)

            val answers = ArrayList<String>()
            var fail: String? = null
            val t0 = System.currentTimeMillis()
            try {
                sub.send(t.taskText) { ev ->
                    when (ev) {
                        is AgentEvent.AssistantDone -> if (ev.fullText.isNotBlank()) answers += ev.fullText
                        is AgentEvent.Failed -> fail = ev.message
                        // 父会话按停止 / delegate_cancel ⇒ 子代理也是“取消”（不是失败）
                        is AgentEvent.Cancelled -> fail = "已取消（父会话按了停止或 delegate_cancel）"
                        else -> {}
                    }
                }
            } catch (e: Throwable) {
                DelegateStore.finish(
                    t.taskId, DelegateStore.State.FAILED,
                    "子代理执行异常：${e.message ?: e.javaClass.simpleName}",
                    unresolved = listOf("「${DelegateStore.brief(t.taskText)}」未完成"),
                    toolsUsed = allowed.toList(),
                )
                return
            }
            val ms = System.currentTimeMillis() - t0
            android.util.Log.i(
                "NephosSubagent",
                "${t.taskId} 完成 ms=$ms 工具=${allowed.joinToString(",")} 路径=${readable.joinToString(",")}" +
                    " 结论=${answers.lastOrNull()?.length ?: 0}字 fail=${fail ?: "无"}",
            )

            val f = fail
            if (f != null) {
                val st = if (f.contains("取消")) DelegateStore.State.CANCELLED else DelegateStore.State.FAILED
                DelegateStore.finish(
                    t.taskId, st, f,
                    unresolved = listOf("「${DelegateStore.brief(t.taskText)}」未完成"),
                    toolsUsed = allowed.toList(),
                )
                return
            }
            val summary = answers.lastOrNull()?.trim().orEmpty()
            if (summary.isEmpty()) {
                DelegateStore.finish(
                    t.taskId, DelegateStore.State.FAILED,
                    "子代理没有返回结论（模型空回 / 工具轮用尽）",
                    unresolved = listOf("「${DelegateStore.brief(t.taskText)}」未完成"),
                    toolsUsed = allowed.toList(),
                )
                return
            }
            DelegateStore.finish(
                t.taskId, DelegateStore.State.DONE, summary,
                toolsUsed = allowed.toList(),
            )
        }

        // ⑤ 提交（立刻返回）：并发上限 2 + 3 分钟内重复提交闸都在 Store 里
        val r = DelegateStore.submit(
            parentSessionId = scope.sessionId,
            parentConvId = convId,
            taskText = task,
            toolsUsed = allowed.toList(),
            taskId = taskId,
            runner = ::runChild,
        )
        return when (r) {
            is DelegateStore.SubmitResult.Rejected -> resultJson(
                "failed", r.reason,
                unresolved = listOf("「${DelegateStore.brief(task)}」没有提交"),
                taskId = taskId, origin = scope.origin, note = notes.toString(),
            )
            is DelegateStore.SubmitResult.Accepted -> resultJson(
                "started",
                "已开始（后台执行中，状态：${DelegateStore.label(r.state)}）",
                taskId = r.taskId,
                origin = scope.origin,
                note = "已开始，完成后会通知你；可用 delegate_status 查询 / delegate_cancel 取消 · " +
                    notes.toString(),
            )
        }
    }

    // ==================== ★★ 子任务查询 / 取消（只作用于本会话）====================

    /** `delegate_status`：不传参 = 列出本会话全部；传 taskId = 单个详情 */
    private fun runDelegateStatus(argsJson: String?, convId: Long): String {
        val o = try { JSONObject(argsJson ?: "{}") } catch (_: Exception) { JSONObject() }
        val id = o.optString("taskId").trim().ifBlank { o.optString("id").trim() }
        if (id.isNotBlank()) {
            val t = DelegateStore.get(id)
                ?: return "查不到子任务 $id（可能已被清理）。用 delegate_status 不带参数看本会话现在的任务列表。"
            if (t.parentConvId != convId)
                return "查不到子任务 $id —— ★ 子任务按会话隔离，你只查得到本会话派出的那些。"
            return buildString {
                append("子任务 ").append(t.taskId).append("：").append(DelegateStore.label(t.state)).append('\n')
                append("· 任务：").append(DelegateStore.brief(t.taskText, 120)).append('\n')
                append("· 工具：").append(if (t.toolsUsed.isEmpty()) "无" else t.toolsUsed.joinToString("、")).append('\n')
                append("· 耗时：").append(t.elapsedMs()).append(" ms").append('\n')
                if (t.state == DelegateStore.State.QUEUED)
                    append("· 说明：在排队（同时最多跑 ").append(DelegateStore.MAX_RUNNING).append(" 个）\n")
                append("· 结论：").append(t.summary.ifBlank { if (t.state.isFinal) "（空）" else "（还没出结果）" }).append('\n')
                append("· 未解决：")
                append(if (t.unresolved.isEmpty()) "无" else t.unresolved.joinToString("；"))
                append('\n')
                if (t.artifacts.isNotEmpty()) append("· 产物：").append(t.artifacts.joinToString("、")).append('\n')
                append("· 结果已取走：").append(if (t.consumed) "是（已通知过）" else "否（下一轮会通知你）")
            }
        }
        val all = DelegateStore.list(convId)
        if (all.isEmpty())
            return "本会话没有子任务。要派活：delegate(task=\"…\") —— 它会立刻返回 taskId，跑完自动通知你。"
        val shown = all.takeLast(20)
        return buildString {
            append("本会话子任务共 ").append(all.size).append(" 个（最多列 20 条）：\n")
            shown.forEach { t ->
                append("- ").append(t.taskId).append(" [").append(DelegateStore.label(t.state)).append("] ")
                append(DelegateStore.brief(t.summary.ifBlank { t.taskText }, 60)).append('\n')
            }
            if (all.size > shown.size) append("…（更早的 ").append(all.size - shown.size).append(" 条已省略）\n")
            append("（详情：delegate_status(taskId=\"sub-…\")；取消：delegate_cancel(taskId=\"sub-…\")）")
        }.trimEnd()
    }

    /** `delegate_cancel`：取消本会话的一个子任务（排队 ⇒ 直接作废；在跑 ⇒ abort 那次请求） */
    private fun runDelegateCancel(argsJson: String?, convId: Long): String {
        val o = try { JSONObject(argsJson ?: "{}") } catch (_: Exception) { JSONObject() }
        val id = o.optString("taskId").trim().ifBlank { o.optString("id").trim() }
        if (id.isBlank()) return "缺少参数 taskId（要取消哪个子任务）—— 用 delegate_status 看本会话的 taskId。"
        val t = DelegateStore.get(id) ?: return "查不到子任务 $id —— 可能已被清理。"
        if (t.parentConvId != convId)
            return "不能取消 $id：它不是本会话派出的任务（★ 子任务按会话隔离）。"
        if (t.state.isFinal)
            return "子任务 $id 已经结束（${DelegateStore.label(t.state)}）—— 不需要取消。" +
                "要看结果：delegate_status(taskId=\"$id\")"
        val wasQueued = t.state == DelegateStore.State.QUEUED
        val ok = DelegateStore.cancel(id)
        return if (ok) {
            if (wasQueued) "已取消 $id（它还在排队，没开跑 ⇒ 没有产生费用）。"
            else "已取消 $id（正在跑的请求已 abort，状态 CANCELLED）。"
        } else {
            "取消失败：$id 此刻已经不是可取消的状态（可能刚跑完）—— 用 delegate_status 看最新状态。"
        }
    }

    /**
     * 子代理结果的**固定字段**（给 UI 卡片/上层解析用，别自由发挥，也别让 UI 拆 note 里的文字）：
     *   status     = done | failed | cancelled
     *   summary    = 结论
     *   artifacts  = 产物引用（本期只搜索 ⇒ 恒为空数组，字段保留不缩）
     *   unresolved = 没解决的事（没有就空数组）
     *   taskId     = 本次子任务 ID（独立字段）
     *   origin     = 谁派生的（`session=conv-12 task=sub-…`，独立字段）
     *   elapsedMs  = 从派活到收回的毫秒数（独立字段）
     *   note       = 人读的运行备注（剔除的工具、丢弃的路径等），**不含结构化数据**
     */
    private fun resultJson(
        status: String,
        summary: String,
        artifacts: List<String> = emptyList(),
        unresolved: List<String> = emptyList(),
        taskId: String = "",
        origin: String = "",
        elapsedMs: Long = 0L,
        note: String = "",
    ): String = JSONObject().apply {
        put("status", status)
        put("summary", summary)
        put("artifacts", JSONArray(artifacts))
        put("unresolved", JSONArray(unresolved))
        put("taskId", taskId)
        put("origin", origin)
        put("elapsedMs", elapsedMs)
        if (note.isNotBlank()) put("note", note)
    }.toString()

    private fun fn(name: String, desc: String, props: JSONObject, required: Array<String>) = JSONObject().apply {
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", name)
            put("description", desc)
            put("parameters", JSONObject().apply {
                put("type", "object")
                put("properties", props)
                put("required", JSONArray(required.toList()))
            })
        })
    }
}

// ───────────────── ★★ 2026-12-06：人格级「允许操作手机」的判定（只此一处，别在别处再写一套） ─────────────────

/** 这把人格开关在 sp 里的键名（`Prefs.personaFlag(id, "device")`） */
internal const val DEVICE_FLAG = "device"

/** 这个工具名属不属于「操作手机」那两组（宿主域 `host_*` / 点屏输入 `ui_*`） */
internal fun isDeviceTool(name: String): Boolean =
    name.startsWith("host_") || name.startsWith("ui_")

/**
 * 纯函数：默认值怎么判 —— **显式设过就听设置的**；没设过 ⇒ 角色卡不给、普通人格给。
 * ★ 抽出来是为了单测（不碰 Prefs / 数据库）。
 */
internal fun deviceDefault(hasExplicit: Boolean, explicitValue: Boolean, isCard: Boolean): Boolean =
    if (hasExplicit) explicitValue else !isCard

/** 这个人格此刻能不能操作手机（注册处与执行侧共用；子代理那条路走它自己的白名单） */
internal fun deviceAllowed(personaId: Long): Boolean =
    deviceDefault(
        hasExplicit = runCatching { top.nephari.Prefs.hasPersonaFlag(personaId, DEVICE_FLAG) }
            .getOrDefault(false),
        explicitValue = runCatching { top.nephari.Prefs.personaFlag(personaId, DEVICE_FLAG, true) }
            .getOrDefault(true),
        isCard = runCatching { top.nephari.data.PersonaStore.isCardPersona(personaId) }
            .getOrDefault(false),
    )
