package top.nephari.exec

/**
 * ★★ 四档权限（作者 2026-09-26 19:4x 定）
 *
 * 规格（照档，别自创）：内部设计文档
 *   · 四档 = **su / 管理员(DeviceOwner) / adb / app**
 *   · ★ 不是"一条直线四选一" ✗ —— su 与 管理员/adb **不是同一维度**
 *   · 正确形态 = **按【动作类型】挑档** ✓ + **逐档降级** ✓
 *   · 落架构：`su / adb` 走**助手进程**；★ **管理员 = App 自己直接调 DevicePolicyManager（不走助手）**；`app` = 没特权
 *
 * 本文件只放**静态口径**（档位 / 动作类型 / 降级链 / caps 表）；
 * 真正"挑档 + 降级 + 留日志"在 [TierRouter]。
 */
enum class PrivTier(
    /** 持久化用的稳定 id（不要改：改了会读不回用户设置） */
    val id: String,
    val label: String,
    /** 界面上的短名（表头用） */
    val short: String,
    val desc: String,
) {
    SU("su", "su（root）", "su", "root（刷机得到）：最强、无白名单、有眼睛有手 —— 代价：得有 root。"),
    ADMIN("admin", "管理员（DeviceOwner）", "管理员", "系统认可的策略身份：管理类免点且持久、跨重启；代价：没眼睛没手（做不到截屏/输入）。"),
    ADB("adb", "adb（shell）", "adb", "uid 2000 shell：有眼睛有手（截屏/输入/dumpsys/任意设置）；代价：身份临时、要激活。"),
    APP("app", "app（无特权）", "app", "天生就有：什么特权都没有 —— 动作**如实返回“没权限”**，不静默假装成功 ✗。"),
}

/** ★ 动作类型（规格两张表：表A 管理类 / 表B 操作类） */
enum class ActionKind(val label: String) {
    /** 改变系统/应用状态（装卸 / 隐藏 / 权限 / 策略 / 设置） */
    MGMT("管理类"),

    /** 看/动界面、抓系统信息（截屏 / 输入 / dumpsys / 读受保护目录） */
    OPS("操作类"),
}

/**
 * ★ 降级链（照规格两张表 —— **一处定义**，别在路由里另写一份）
 *
 *   管理类 ⇒ 管理员 ✓ → su → adb → 明说 ✗
 *   操作类 ⇒ su → adb → 明说 ✗（管理员没眼睛没手，不在链上）
 */
object TierChain {
    //   ★ app 档放在链尾：它是“什么特权都没有”的**终点** —— 走到它就**如实返回“没权限”** ✗
    //     （不许静默假装成功）；用户若把 app 也关掉，链就只剩“都不行”。
    fun chain(kind: ActionKind): List<PrivTier> = when (kind) {
        ActionKind.MGMT -> listOf(PrivTier.ADMIN, PrivTier.SU, PrivTier.ADB, PrivTier.APP)
        ActionKind.OPS -> listOf(PrivTier.SU, PrivTier.ADB, PrivTier.APP)
    }
}

/** 能力位标记（caps 表用） */
enum class Mark(val glyph: String) {
    YES("✅"),
    /** 只有白名单键那部分做得到（见管理员档白名单） */
    PART("△"),
    NO("✗"),
}

/** caps 表一行（四档 × 一个能力位） */
data class CapRow(
    val name: String,
    val marks: Map<PrivTier, Mark>,
    /** 备注（给用户看的口径，写清"为什么"） */
    val note: String,
) {
    fun mark(t: PrivTier): Mark = marks[t] ?: Mark.NO
}

/**
 * ★★ caps 表（能力位 · 四档 × 矩阵）
 *
 * 依据 内部设计文档 的真机实测（**不是照文档信的**）：
 *   · 管理员档改设置 = **仅白名单键**（实测能改 7 个 / 改不了 9 个；白名单随 ROM 变 ⇒ 只能逐条试）
 *   · 管理员档 = **没眼睛没手**（无截屏 API、无输入注入）
 *   · 内核级只读 = **只有 root 档**（proot 档只是"不给写入口"）
 */
object CapsTable {

    val rows: List<CapRow> = listOf(
        CapRow(
            "静默装 / 卸", mapOf(
                PrivTier.SU to Mark.YES, PrivTier.ADMIN to Mark.YES,
                PrivTier.ADB to Mark.YES, PrivTier.APP to Mark.NO),
            "admin=PackageInstaller 无确认；adb=pm install/uninstall",
        ),
        CapRow(
            "隐藏 / 冻结应用", mapOf(
                PrivTier.SU to Mark.YES, PrivTier.ADMIN to Mark.YES,
                PrivTier.ADB to Mark.NO, PrivTier.APP to Mark.NO),
            "adb 做不了：pm hide 要 MANAGE_USERS（实测 SecurityException）",
        ),
        CapRow(
            "授予 / 撤销运行时权限", mapOf(
                PrivTier.SU to Mark.YES, PrivTier.ADMIN to Mark.YES,
                PrivTier.ADB to Mark.YES, PrivTier.APP to Mark.NO),
            "三档都能：setPermissionGrantState / pm grant|revoke",
        ),
        CapRow(
            "改系统设置", mapOf(
                PrivTier.SU to Mark.YES, PrivTier.ADMIN to Mark.PART,
                PrivTier.ADB to Mark.YES, PrivTier.APP to Mark.NO),
            "管理员**仅白名单键**（实测能改 7 / 改不了 9；随 ROM 变）；任意键仍得 su/adb",
        ),
        CapRow(
            "设备策略类（禁用相机 / 锁屏）", mapOf(
                PrivTier.SU to Mark.YES, PrivTier.ADMIN to Mark.YES,
                PrivTier.ADB to Mark.NO, PrivTier.APP to Mark.NO),
            "adbd/cmd device_policy 都没有这类命令 ⇒ DO 专属 API",
        ),
        CapRow(
            "截屏 / 输入 / 读界面（眼睛和手）", mapOf(
                PrivTier.SU to Mark.YES, PrivTier.ADMIN to Mark.YES,
                PrivTier.ADB to Mark.YES, PrivTier.APP to Mark.YES),
            "★ 无障碍执行器（ui.*）给**所有档**补上眼睛和手 —— **前提：用户已开无障碍**（+ ui 域已授权）；" +
                "关掉无障碍 ⇒ 即刻失效。原生路径：su ✅（screencap/input/dumpsys）· adb ✅（同）；" +
                "管理员**原生做不到**（没眼睛没手）· 普通**原生做不到** —— 这两格 ✅ 是**无障碍赚来的**。",
        ),
        CapRow(
            "读受保护目录", mapOf(
                PrivTier.SU to Mark.YES, PrivTier.ADMIN to Mark.NO,
                PrivTier.ADB to Mark.NO, PrivTier.APP to Mark.NO),
            "实测只有 root 读得到 /data/misc/adb",
        ),
        CapRow(
            "开机自启 / 常驻", mapOf(
                PrivTier.SU to Mark.YES, PrivTier.ADMIN to Mark.YES,
                PrivTier.ADB to Mark.NO, PrivTier.APP to Mark.NO),
            "admin 跨重启存活；adb 身份来自连接本身、不跨重启",
        ),
        CapRow(
            "内核级只读（沙盒文件池）", mapOf(
                PrivTier.SU to Mark.YES, PrivTier.ADMIN to Mark.NO,
                PrivTier.ADB to Mark.NO, PrivTier.APP to Mark.NO),
            "★ 乙-6（r197）：沙盒执行**统一走 proot** ⇒ 现行沙盒只是「不给写入口」；" +
                "真内核级只读（bind -o ro / remount,ro）只有**真 chroot** 做得到 —— 那条路**保留为回退**（ExecTool.sandboxViaChroot）。",
        ),
    )

    /** 管理员档白名单键（实测能改的 + 候选）——给 UI 一个提示，不当作承诺 */
    const val ADMIN_WHITELIST_NOTE =
        "实测能吃上（这台 ROM）：stay_on_while_plugged_in / wifi_on / adb_enabled / " +
            "development_settings_enabled / auto_time / auto_time_zone / skip_first_use_hints；" +
            "亮度 · 息屏 · 移动数据 · 震动 · 音效 · 输入法 · 无障碍 · 锁屏 类**改不了**。" +
            "★ 白名单随版本/ROM 变 ⇒ 只能逐条试，别照文档信。"

    /**
     * 哪些动作属于【操作类】（其余按管理类处理；拿不准的兜底走 su 那条链）
     * ★ 2026-09-26 r172：文件进出口三件套（`host.fs.read/write/delete`）⇒ **操作类**。
     *   理由（照 caps 表）：**管理员档没有文件 API**（✗），把文件动作放进管理类链只会白试它一格；
     *   su → adb → app 这条链才与 caps 表一致（su ✓ ／ adb ✓ 普通文件 ／ 受保护目录只有 su）。
     */
    fun kindOf(action: String): ActionKind = when (action) {
        "host.screencap", "host.input", "host.dumpsys", "host.readfile",
        "host.fs.read", "host.fs.write", "host.fs.delete",
        // ★★ r175：ui 域（眼睛和手）与「adb 自开无障碍」⇒ 操作类
        "ui.dump", "ui.click", "ui.setText", "ui.gesture", "ui.scroll",
        "host.a11y.enable", "host.a11y.disable",
        "host.ui.dump", "host.app.start", "host.app.stop", "host.settings.get" -> ActionKind.OPS
        else -> ActionKind.MGMT
    }
}
