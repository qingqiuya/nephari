package top.nephari.exec

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * ★★ 乙-1 · 许可模型 ＋ 判口（2026-09-27）
 *
 * 规格：内部设计文档（§2 许可模型 / §3 判口 / §6 判据 / §7 不动 / §8 拆棒）
 *
 * 一句话：**「能力」照旧想加就加，「许可」由这张表 ＋ 唯一判口说了算** —— 默认保守、用户可控、留痕可收回。
 *
 * ── 许可三层（§2）
 *   ① **全局默认**：没单独设置的能力位都按它 —— 三态 `自动 / 每次问 / 禁止`
 *   ② **按能力位**：每个能力位可单独设三态（覆盖全局默认）
 *   ③ ★ **一次授权终身免验证**：答过一次「允许」⇒ **记住**（能力位 ＋ **归一化后的目标哈希**），
 *      之后**自动放行**；★ **可逐条收回**。目标记的是**完整命令/路径**（✗ 不许只留可执行名）。
 *
 * ── 判口（§3）
 *   仍是 `exec/TierRouter.kt` —— ★ 许可判定**拦在「挑档」之前**（先判允不允许，再挑用哪档）。
 *
 * ── 不动（§7）
 *   ✗ 四档（su/管理员/adb/app）· ✗ 危险动作默认全关 · ✗ 能力清单形态 · ✗ helper 协议
 *
 * ── 判据（§6）
 *   未设 ⇒ 按保守默认（危险类被拒 / 信息类自动放行）· 设「禁止」⇒ 直接拒 ·
 *   设「每次问」⇒ 本棒用钩子模拟「允许/跳过」· 答过一次 ⇒ 第二次不再问 · 撤销记忆 ⇒ 下次又问 ·
 *   同一能力位不同目标不串 · 全程有痕。
 */

/** 三态许可 */
enum class PermState(val id: String, val label: String) {
    AUTO("auto", "自动"),
    ASK("ask", "每次问"),
    DENY("deny", "禁止");

    companion object {
        fun byId(s: String?): PermState? = entries.firstOrNull { it.id == s?.trim()?.lowercase() }

        /** 认中/英/近义（钩子与（将来）UI 共用） */
        fun byHuman(s: String?): PermState? = when (s?.trim()?.lowercase()) {
            "auto", "自动", "allow", "放行", "on" -> AUTO
            "ask", "每次问", "问", "询问" -> ASK
            "deny", "禁止", "关", "off", "forbid", "block" -> DENY
            else -> null
        }
    }
}

/** 能力位分类（决定**内置保守默认**） */
enum class PermClass(val label: String) {
    /** 危险类 ⇒ 内置默认 **禁止**（危险动作默认全关 ⇒ 不变） */
    DANGER("危险"),
    /** 零权限信息类 ⇒ 内置默认 **自动**（时间/天气/设备信息… 读一读而已） */
    INFO("信息"),
    /**
     * ★★ 乙-4（2026-09-27）：**触屏/隐私类** ⇒ 内置默认 **每次问**。
     *   「碰屏幕＝碰隐私 ⇒ 保守，但**能用**」—— 未设时走 ASK 卡（答一次「允许」⇒ 记住，之后不问）。
     */
    TOUCH("触屏"),
}

/**
 * ★ 能力位（一个「位」= 一族同类动作；名字/权限面分开，别混）
 *   · 危险类 6 个（默认禁止）：host_exec / uninstall / read_file / write_file / delete_file / settings_put
 *   · ★ 触屏类 1 个（默认**每次问**）：ui_actions（乙-4；旧 `ui_control` 已退役 —— 不再是危险动作开关）
 *   · 信息类 2 个（默认自动）：info_read / app_control
 */
enum class PermSlot(
    val id: String,
    val label: String,
    val klass: PermClass,
    val actions: List<String>,
) {
    // ── 危险类（内置默认：禁止）──────────────────────────────
    SYS_EXEC(
        "host_exec", "通用口 host.exec（真·整机 root，一条命令）", PermClass.DANGER,
        listOf("host.exec", "host.PHONE_ROOT_EXEC"),
    ),
    UNINSTALL(
        "uninstall", "卸载应用（host.uninstall）", PermClass.DANGER,
        listOf("host.uninstall"),
    ),
    READ_FILE(
        "read_file", "读手机文件（host.fs.read；★ 读【受保护目录】只有 su）", PermClass.DANGER,
        listOf("host.fs.read"),
    ),
    WRITE_FILE(
        "write_file", "写手机文件（host.fs.write；★ 写的是手机上的真文件）", PermClass.DANGER,
        listOf("host.fs.write"),
    ),
    DELETE_FILE(
        "delete_file", "删手机文件（host.fs.delete；★ 删了就真没了）", PermClass.DANGER,
        listOf("host.fs.delete"),
    ),
    SETTINGS_PUT(
        "settings_put", "改系统设置（host.settings.put）", PermClass.DANGER,
        listOf("host.settings.put"),
    ),
    // ★★ 乙-6（r197）：往沙盒 rootfs 装系统包 = **申请动作**（危险类 ⇒ 默认禁止）
    //   沙盒自己（proot·App uid）装不了系统包 ⇒ 模型只能【申请】（走 host.pkg.install）
    PKG_INSTALL(
        "pkg_install", "往沙盒装系统包（host.pkg.install；helper 以 root 装进 rootfs）", PermClass.DANGER,
        listOf("host.pkg.install"),
    ),
    // ★★ 乙-4（2026-09-27）：无障碍**档**（能不能用这个能力）照旧由「无障碍档」管（不动）；
    //   **具体动作**（ui.*）⇒ 进许可表，**默认「每次问」**（碰屏幕＝碰隐私 ⇒ 保守但能用）。
    //   ★ 从「危险动作」里**退役** `ui_control` 那格 —— ✗ 不再留两套闸。
    //   ★ host.a11y.enable / disable = **无障碍档的开关动作**（属能力管理，不再是许可条目）
    //     ⇒ 由「无障碍档」那块 UI（状态 ＋ 一键开/关）管，不在此表。
    UI_ACTIONS(
        "ui_actions", "无障碍动作 ui.*（读屏 / 点击 / 输入 / 手势 / 滚动）", PermClass.TOUCH,
        listOf("ui.dump", "ui.click", "ui.setText", "ui.gesture", "ui.scroll"),
    ),

    // ── 零权限信息类（内置默认：自动）──────────────────────────
    INFO_READ(
        "info_read", "读设备信息 / 状态（dumpsys · settings get · adb id/list）", PermClass.INFO,
        listOf("host.dumpsys", "host.settings.get", "host.adb.id", "host.adb.list"),
    ),
    APP_CONTROL(
        "app_control", "启动 / 停止应用 · 读界面层级（host.app.start · host.app.stop · host.ui.dump）",
        PermClass.INFO,
        listOf("host.app.start", "host.app.stop", "host.ui.dump"),
    );

    /** ★ 内置保守默认（出厂值）：危险类=禁止；信息类=自动；★ 触屏/隐私类=每次问（乙-4） */
    val builtin: PermState
        get() = when (klass) {
            PermClass.DANGER -> PermState.DENY
            PermClass.INFO -> PermState.AUTO
            PermClass.TOUCH -> PermState.ASK
        }
}

/**
 * ★★ 许可判定结果（判口给 TierRouter 的答复）
 */
data class PermVerdict(
    /** 允不允许 */
    val allow: Boolean,
    /** 判定类别（如实：为什么） */
    val kind: Kind,
    /** 给人/模型看的**判定原文** */
    val detail: String,
    val slot: PermSlot?,
    /** 归一化后的目标（完整命令/路径；✗ 不是只留可执行名） */
    val target: String,
    /** 目标哈希（逐条可见可撤） */
    val hash: String?,
) {
    enum class Kind(val cn: String) {
        /** 不在许可表内 ⇒ 不拦（口径：表里没有的不归这张表管） */
        NOT_MAPPED("不在许可表内"),
        /** 状态=自动 ⇒ 直接放行 */
        AUTO("自动放行"),
        /** ★ 答过一次 ⇒ 记忆命中 ⇒ 自动放行（终身免验证） */
        REMEMBERED("记忆放行（一次授权终身免验证）"),
        /** 每次问 ⇒ 钩子模拟「允许」⇒ 执行 ＋ 记住 */
        ASK_ALLOWED("每次问·本次允许（已记住）"),
        /** 每次问 ⇒ 钩子模拟「跳过」⇒ **立即如实拒** */
        ASK_SKIPPED("每次问·本次被跳过"),
        /** 每次问 ⇒ 还没答（本棒无 UI ⇒ 如实暂不执行） */
        ASK_PENDING("每次问·待确认"),
        /** 用户设了「禁止」⇒ 直接拒 */
        DENY_USER("禁止（你设的）"),
        /** 没单独设置 ⇒ 按**保守内置默认**拒（危险默认为止） */
        DENY_DEFAULT("未授权（默认关）"),
    }
}

/**
 * ★★ 许可模型（唯一判口的判据源）
 *
 * 存储落 `agent` 这份 SharedPreferences（与 [top.nephari.Prefs] 同一份 ⇒ 与旧开关天然互通）。
 */
object Perms {

    const val TAG = "NephariPerm"
    private const val FILE = "agent"

    // ---- 键约定 ----
    //   perm.global            → 全局默认（三态 id）
    //   perm.gset              → 用户是否显式设过全局（没设过 ⇒ 各能力位按【内置保守默认】）
    //   perm.slot.<slotId>     → 该能力位单独设置（三态 id；存在即「用户设过」）
    //   perm.mem               → 记忆表（JSON 数组）
    private const val K_GLOBAL = "perm.global"
    private const val K_GSET = "perm.gset"
    private const val K_MEM = "perm.mem"
    private fun kSlot(slot: PermSlot) = "perm.slot." + slot.id

    @Volatile private var sp: SharedPreferences? = null
    fun init(ctx: Context) {
        sp = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }
    private fun sp(ctx: Context? = null): SharedPreferences? {
        var s = sp
        if (s == null && ctx != null) { init(ctx); s = sp }
        return s
    }

    /**
     * ★ 乙-1 一次性迁移：旧的 `grant_<slotId>=true`（旧「危险动作开关」已授权）⇒ 采纳为「自动」。
     *   只在**首次**跑一次（`perm.migrated` 封口）；之后用户把某位清回出厂也不会被旧键复活。
     */
    fun migrateOldGrants(prefix: String = "grant_") {
        val s = sp() ?: return
        if (s.getBoolean("perm.migrated", false)) return
        val e = s.edit()
        PermSlot.entries.forEach { slot ->
            if (!s.contains(kSlot(slot)) && s.getBoolean(prefix + slot.id, false)) {
                e.putString(kSlot(slot), PermState.AUTO.id)
            }
        }
        e.putBoolean("perm.migrated", true)
        e.apply()
    }

    // ==================== ① 全局默认 ＋ ② 按能力位 ====================

    /** 全局默认（默认「每次问」——保守；★ 仅当用户显式设过才盖过各能力位内置默认） */
    fun globalState(): PermState =
        PermState.byId(sp()?.getString(K_GLOBAL, null)) ?: PermState.ASK

    /** 全局是否被用户显式设过 */
    fun globalTouched(): Boolean = sp()?.getBoolean(K_GSET, false) ?: false

    fun setGlobal(s: PermState) {
        sp()?.edit()?.putString(K_GLOBAL, s.id)?.putBoolean(K_GSET, true)?.apply()
    }

    /** ★ 乙-3：清掉全局设置 ⇒ 各能力位回落到自己的**出厂保守默认**（回退链：单位 → 全局 → 内置默认） */
    fun clearGlobal() {
        if (sp() == null) return
        sp()?.edit()?.remove(K_GLOBAL)?.putBoolean(K_GSET, false)?.apply()
    }

    /** 该能力位**是否被用户单独设过** */
    fun isSet(slot: PermSlot): Boolean = sp()?.contains(kSlot(slot)) ?: false

    /** 该能力位**单独设置值**（没设过 ⇒ null） */
    fun explicit(slot: PermSlot): PermState? =
        if (isSet(slot)) PermState.byId(sp()?.getString(kSlot(slot), null)) else null

    fun setSlot(slot: PermSlot, s: PermState) {
        sp()?.edit()?.putString(kSlot(slot), s.id)?.apply()
    }

    /** ★ 清掉单位设置 ⇒ 回到回退链（全局 / 内置默认） */
    fun clearSlot(slot: PermSlot) {
        sp()?.edit()?.remove(kSlot(slot))?.apply()
    }

    /**
     * ★★ **有效态**（判口实际用的那个）：
     *   单位设置 → 覆盖 →（全局若被显式设过 → 全局）→ 否则 → 该能力位的**内置保守默认**
     */
    fun effective(slot: PermSlot): PermState =
        explicit(slot) ?: if (globalTouched()) globalState() else slot.builtin

    /** 有效态的**来源**（给界面/汇报如实说：是用户设的 / 全局 / 出厂默认） */
    fun sourceOf(slot: PermSlot): String = when {
        explicit(slot) != null -> "你单位设的"
        globalTouched() -> "跟随全局"
        else -> "出厂默认（" + slot.klass.label + "类）"
    }

    // ==================== ③ 一次授权终身免验证（记忆表）====================

    data class Mem(
        val slot: String,
        /** ★ 完整命令/路径（不是只留可执行名） */
        val target: String,
        val hash: String,
        val at: Long,
        /** 建这条记忆时那次动作 */
        val action: String,
        /** 那次的结果 */
        val result: String,
        /** 谁调的 */
        val by: String,
    )

    fun memory(): List<Mem> {
        val raw = sp()?.getString(K_MEM, null) ?: return emptyList()
        return runCatching {
            val a = JSONArray(raw)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                Mem(
                    o.optString("slot"), o.optString("target"), o.optString("hash"),
                    o.optLong("at"), o.optString("action"), o.optString("result"), o.optString("by"),
                )
            }
        }.getOrDefault(emptyList())
    }

    /** 该能力位 ＋ 目标哈希 是否已记住 */
    fun hasMemory(slot: PermSlot, hash: String): Boolean =
        memory().any { it.slot == slot.id && it.hash == hash }

    /** 记住一条（幂等：同 slot＋hash 覆盖刷新） */
    fun remember(slot: PermSlot, target: String, hash: String, action: String, result: String, by: String) {
        val list = memory().filterNot { it.slot == slot.id && it.hash == hash }.toMutableList()
        list.add(0, Mem(slot.id, target, hash, System.currentTimeMillis(), action, result, by))
        val a = JSONArray()
        list.forEach { m ->
            a.put(JSONObject().apply {
                put("slot", m.slot); put("target", m.target); put("hash", m.hash)
                put("at", m.at); put("action", m.action); put("result", m.result); put("by", m.by)
            })
        }
        sp()?.edit()?.putString(K_MEM, a.toString())?.apply()
    }

    /** ★ 逐条收回（按哈希） */
    fun revoke(hash: String): Boolean {
        val list = memory()
        val hit = list.any { it.hash == hash }
        if (hit) write(list.filterNot { it.hash == hash })
        return hit
    }

    /** 按能力位收回该位的全部记忆（返回收回条数） */
    fun revokeSlot(slot: PermSlot): Int {
        val list = memory()
        val kept = list.filterNot { it.slot == slot.id }
        if (kept.size != list.size) write(kept)
        return list.size - kept.size
    }

    fun clearMemory() { sp()?.edit()?.remove(K_MEM)?.apply() }

    private fun write(list: List<Mem>) {
        val a = JSONArray()
        list.forEach { m ->
            a.put(JSONObject().apply {
                put("slot", m.slot); put("target", m.target); put("hash", m.hash)
                put("at", m.at); put("action", m.action); put("result", m.result); put("by", m.by)
            })
        }
        sp()?.edit()?.putString(K_MEM, a.toString())?.apply()
    }

    // ==================== 目标归一化 ＋ 哈希 ====================

    /**
     * ★ 归一化口径：**记完整命令/目标**（✗ 只留可执行名 —— `rm -rf /` 与 `rm a.txt` 差别大）。
     *   · 路径类：去掉 `host:` 域标，留绝对路径
     *   · 写文件：只取路径那一段（内容变了不该重新授权）
     *   · 其余：整段 payload（去首尾空白）
     */
    fun normalize(action: String, payload: String): String {
        var p = payload.trim()
        if (action == "host.fs.write") p = p.substringBefore('\n').trim()
        if (p.startsWith("host:")) p = p.removePrefix("host:").trim()
        return p
    }

    /** 目标哈希（短 = 前 16 位 sha256；唯一性够用，逐条可见可撤） */
    fun hashOf(target: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(target.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }.take(16)
    }

    // ==================== 动作 → 能力位 ====================

    private val BY_ACTION: Map<String, PermSlot> =
        PermSlot.entries.flatMap { s -> s.actions.map { it to s } }.toMap()

    fun slotOf(action: String): PermSlot? = BY_ACTION[action]

    // ==================== 每次问 · 钩子模拟（本棒无 UI，§6 判据③）====================

    /** 模拟答案：null=没答 / true=允许 / false=跳过（★ 用掉即清，只对**下一次** ASK 生效） */
    @Volatile private var sim: Boolean? = null
    fun simAllow() { sim = true }
    fun simSkip() { sim = false }
    fun simClear() { sim = null }
    fun simValue(): Boolean? = sim

    // ==================== ★★ 判口 ====================

    /**
     * ★★ 许可判定（**唯一判口**，TierRouter 在「挑档」之前调它）
     *
     * @param action  语义化动作名
     * @param payload 参数（决定「目标」）
     * @param by      谁调的（有痕用；`model` / `hook` / `ui` / `a11y`…）
     */
    fun gate(action: String, payload: String, by: String = "model", consume: Boolean = true): PermVerdict {
        val slot = slotOf(action)
            ?: return PermVerdict(true, PermVerdict.Kind.NOT_MAPPED, "许可不拦：`$action` 不在许可表内", null, "", null)
        val state = effective(slot)
        val target = normalize(action, payload)
        val hash = hashOf(target)
        val set = isSet(slot)
        val src = sourceOf(slot)

        // ① 禁止 ⇒ 直接拒（如实区分：你设的 / 出厂默认）
        if (state == PermState.DENY) {
            val userDenied = (set && explicit(slot) == PermState.DENY) ||
                (!set && globalTouched() && globalState() == PermState.DENY)
            return if (userDenied) {
                val where = if (set) "你在许可表里把「${slot.label}」设成了「禁止」"
                else "你把**全局默认**设成了「禁止」（该位未单独设置 ⇒ 跟随全局）"
                PermVerdict(false, PermVerdict.Kind.DENY_USER,
                    "禁止（你设的）：`$action` —— $where", slot, target, hash)
            } else {
                PermVerdict(false, PermVerdict.Kind.DENY_DEFAULT,
                    "未授权（默认关）：`$action` —— 「${slot.label}」（${slot.klass.label}类，出厂默认=禁止）" +
                        "；要放行请在许可表里改成「自动」，或设为「每次问」后本次答一次「允许」（终身免验证）",
                    slot, target, hash)
            }
        }

        // ② 自动 ⇒ 直接放行
        if (state == PermState.AUTO) {
            return PermVerdict(true, PermVerdict.Kind.AUTO, "自动放行：`$action`（${slot.label}；$src=自动）", slot, target, hash)
        }

        // ③ 每次问：先看记忆（答过一次 ⇒ 终身免验证）
        if (hasMemory(slot, hash)) {
            return PermVerdict(true, PermVerdict.Kind.REMEMBERED,
                "记忆放行：`$action`（${slot.label}）—— 目标「${target.ifBlank { "(无目标)" }}」答过一次 ⇒ 终身免验证（可逐条收回）",
                slot, target, hash)
        }
        // 本棒无 UI ⇒ 用钩子模拟「允许 / 跳过」（preview 时不消耗）
        when (sim) {
            true -> {
                if (consume) sim = null
                return PermVerdict(true, PermVerdict.Kind.ASK_ALLOWED,
                    "每次问·本次允许：`$action`（${slot.label}）—— 已记住：目标「${target.ifBlank { "(无目标)" }}」此后自动放行",
                    slot, target, hash)
            }
            false -> {
                if (consume) sim = null
                return PermVerdict(false, PermVerdict.Kind.ASK_SKIPPED,
                    "本次被跳过：`$action`（${slot.label}）—— 本次调用你选了「跳过」⇒ 如实不执行",
                    slot, target, hash)
            }
            null -> {
                return PermVerdict(false, PermVerdict.Kind.ASK_PENDING,
                    "每次问·待确认：`$action`（${slot.label}）—— 已出**内联确认卡**（卡上「允许 / 跳过」；★ 不阻塞，可先继续聊）" +
                        "；无权确认（不在聊天页/无卡 UI）时＝**如实暂不执行**",
                    slot, target, hash)
            }
        }
    }

    // ==================== 状态一览（钩子 / 汇报用）====================

    fun stateLine(): String = buildString {
        append("全局默认=").append(globalState().label)
        append("(").append(if (globalTouched()) "用户设" else "未设·仅作回退").append(")")
        append(" ｜ 记忆条数=").append(memory().size)
        append(" ｜ 模拟=").append(sim?.let { if (it) "允许" else "跳过" } ?: "无")
    }

    fun slotsJson(): JSONArray {
        val a = JSONArray()
        PermSlot.entries.forEach { s ->
            a.put(JSONObject().apply {
                put("id", s.id)
                put("label", s.label)
                put("class", s.klass.label)
                put("builtin", s.builtin.label)
                put("set", isSet(s))
                put("explicit", explicit(s)?.label ?: JSONObject.NULL)
                put("effective", effective(s).label)
                put("source", sourceOf(s))
                put("actions", JSONArray(s.actions))
            })
        }
        return a
    }

    fun memoryJson(): JSONArray {
        val a = JSONArray()
        memory().forEach { m ->
            a.put(JSONObject().apply {
                put("slot", m.slot); put("target", m.target); put("hash", m.hash)
                put("at", m.at); put("action", m.action); put("result", m.result); put("by", m.by)
            })
        }
        return a
    }

    /** 恢复出厂：清全局 / 清各位设置 / 清记忆 / 清模拟 */
    fun resetAll() {
        val e = sp()?.edit() ?: return
        e.remove(K_GLOBAL); e.remove(K_GSET); e.remove(K_MEM)
        PermSlot.entries.forEach { e.remove(kSlot(it)) }
        e.apply()
        simClear()
    }
}
