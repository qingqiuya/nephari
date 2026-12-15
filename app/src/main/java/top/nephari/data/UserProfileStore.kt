package top.nephari.data

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * ★★ r210（乙-19 · 用户档案 · `0.7.75-profile`）
 *
 * 依据：内部设计文档 §「2026-09-27 21:09 追加：用户档案」
 *   · 对用户可修改（设置页）· 对模型可读（常驻摘要 ＋ 工具）· 头像自定义 · ★★ **全局一份（✗ 不绑人格）**
 *
 * 与「人格」的区别（别混）：
 *   · 人格（Persona）  = **AI 的角色**（提示词 · 记忆 · 工作区 · 会话）—— 各自独立
 *   · 用户档案（本档）  = **「你」的信息**（名字/称呼 · 头像 · 简介 · 自定义条目）—— ★ 全局一份，所有人格共用
 *
 * 存储：单独一个 SharedPreferences（`profile`，不并进 `agent`）—— 模型读不到、只在设置页变。
 *   ★ 「全局一份」= 与人格无关 ⇒ 换人格（含新建/切换）看到的都是同一份 ✓
 *
 * ★ 隐私：档案会**随提示发给模型**（常驻摘要 ＋ `user_profile_get`）⇒ 界面明确提示「✗ 别放敏感信息」。
 *   本地存储、头像只落 App 私有目录（✗ 不上传）。
 */

/** 用户档案（★ 全局一份） */
data class UserProfile(
    /** 名字（真名/全名） */
    val name: String = "",
    /** 称呼（模型该怎么叫用户；如「示例用户」） */
    val call: String = "",
    /** ★ 头像：本地图片文件路径（✗ 不上传；空 = 没设） */
    val avatarPath: String = "",
    /** 简介（自由文本） */
    val bio: String = "",
    /** ★ 自定义键值条目（自由加） */
    val extras: List<Pair<String, String>> = emptyList(),
) {
    /** 整档都空（没填过） */
    val isEmpty: Boolean
        get() = name.isBlank() && call.isBlank() && bio.isBlank() && avatarPath.isBlank() && extras.isEmpty()
}

object UserProfileStore {

    private const val TAG = "NephariProfile"
    private const val SP = "profile"
    private const val K_NAME = "up_name"
    private const val K_CALL = "up_call"
    private const val K_AVATAR = "up_avatar"
    private const val K_BIO = "up_bio"
    private const val K_EXTRAS = "up_extras"

    /** ★ 隐私提示（界面与备份说明共用一处原文） */
    const val PRIVACY_NOTE =
        "★ 隐私：档案会【随提示发给模型】（一句话摘要常驻 ＋ 工具 user_profile_get 按需读全文）⇒ ✗ 别放敏感信息（密码/证件号/银行卡等）。\n" +
            "★ 本地存储：头像只存在本机 App 私有目录，✗ 不上传（除非模型请求，内容照常随对话发给模型）。"

    @Volatile private var sp: SharedPreferences? = null

    fun init(c: Context) {
        if (sp == null) sp = c.applicationContext.getSharedPreferences(SP, Context.MODE_PRIVATE)
    }

    private fun s(): SharedPreferences = sp ?: error("UserProfileStore 未 init")

    /** 头像落点（App 私有；✗ 不上传） */
    fun avatarDir(c: Context): File = File(c.filesDir, "profile").apply { mkdirs() }

    fun get(): UserProfile {
        val p = s()
        return UserProfile(
            name = p.getString(K_NAME, "").orEmpty(),
            call = p.getString(K_CALL, "").orEmpty(),
            avatarPath = p.getString(K_AVATAR, "").orEmpty(),
            bio = p.getString(K_BIO, "").orEmpty(),
            extras = parseExtras(p.getString(K_EXTRAS, "").orEmpty()),
        )
    }

    /** ★ commit（同步）—— 判据①「重启还在」要立刻落盘，别用 apply */
    fun save(p: UserProfile): Boolean = runCatching {
        s().edit()
            .putString(K_NAME, p.name.trim())
            .putString(K_CALL, p.call.trim())
            .putString(K_AVATAR, p.avatarPath.trim())
            .putString(K_BIO, p.bio.trim())
            .putString(K_EXTRAS, extrasJson(p.extras))
            .commit()
        Log.i(TAG, "已保存用户档案（名字=${if (p.name.isBlank()) "空" else p.name} ｜ 称呼=${if (p.call.isBlank()) "空" else p.call} ｜ 条目=${p.extras.size} ｜ 头像=${if (p.avatarPath.isBlank()) "无" else "有"}）")
        true
    }.getOrElse { Log.e(TAG, "保存用户档案失败", it); false }

    /** 清空整档（★ 头像文件一并删） */
    fun clear(c: Context) {
        clearAvatarFile(c)
        s().edit().clear().commit()
    }

    // ---------------- ★ 头像（本地选图，✗ 上传） ----------------

    /**
     * 把用户从系统选择器选中的本地图片**拷进 App 私有目录**（✗ 上传）。
     * @return 新的头像路径；失败 ⇒ null（如实）
     */
    fun adoptAvatar(c: Context, uri: Uri): String? = runCatching {
        val bytes = c.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: return null
        val ext = guessExt(runCatching { c.contentResolver.getType(uri) }.getOrNull(), bytes)
        val dir = avatarDir(c)
        val f = File(dir, "avatar-" + System.currentTimeMillis() + "." + ext)
        f.writeBytes(bytes)
        val old = get().avatarPath
        save(get().copy(avatarPath = f.absolutePath))
        if (old.isNotBlank() && old != f.absolutePath) runCatching { File(old).takeIf { it.isFile }?.delete() }
        Log.i(TAG, "头像已落地：${f.name} ${bytes.size}B（本地 App 私有，未上传）")
        f.absolutePath
    }.getOrElse { Log.e(TAG, "头像导入失败", it); null }

    /** 直接指定头像文件（自检/备份还原用；会把内容拷进私有目录） */
    fun setAvatarFromFile(c: Context, src: File): String? = runCatching {
        if (!src.isFile) return null
        val bytes = src.readBytes()
        val dir = avatarDir(c)
        val f = File(dir, "avatar-" + System.currentTimeMillis() + "." + src.extension.ifBlank { guessExt(null, bytes) })
        f.writeBytes(bytes)
        val old = get().avatarPath
        save(get().copy(avatarPath = f.absolutePath))
        if (old.isNotBlank() && old != f.absolutePath) runCatching { File(old).takeIf { it.isFile }?.delete() }
        f.absolutePath
    }.getOrElse { Log.e(TAG, "头像导入(文件)失败", it); null }

    fun clearAvatar(c: Context) {
        clearAvatarFile(c)
        save(get().copy(avatarPath = ""))
    }

    private fun clearAvatarFile(c: Context) {
        val old = get().avatarPath
        if (old.isNotBlank()) runCatching { File(old).takeIf { it.isFile }?.delete() }
    }

    fun avatarFile(p: UserProfile = get()): File? =
        p.avatarPath.takeIf { it.isNotBlank() }?.let { File(it).takeIf { f -> f.isFile } }

    // ---------------- ★★ 模型可读（两条一起） ----------------

    /**
     * ① **常驻注入**：一句话摘要（名字/称呼/简介/最多两条自定义），token 极小。
     *   空档案 ⇒ 空串（不注入 —— 别塞个空壳浪费 token）。
     */
    fun summaryLine(): String {
        val p = get()
        if (p.isEmpty) return ""
        val items = mutableListOf<String>()
        if (p.call.isNotBlank()) items += "称呼：${oneLine(p.call, 24)}"
        if (p.name.isNotBlank()) items += "名字：${oneLine(p.name, 24)}"
        if (p.bio.isNotBlank()) items += "简介：${oneLine(p.bio, 40)}"
        p.extras.filter { it.first.isNotBlank() }.take(2).forEach { (k, v) -> items += "${oneLine(k, 12)}：${oneLine(v, 24)}" }
        if (items.isEmpty()) return ""
        var line = "【用户档案·全局】" + items.joinToString("；")
        if (line.length > 170) line = line.take(170) + "…"
        return line
    }

    /** ② **工具全文**（`user_profile_get`；★ 只读 —— 模型不许改） */
    fun fullText(): String {
        val p = get()
        if (p.isEmpty) {
            return "用户档案：**还没填**（去 设置 → 用户档案 里填；★ 全局一份，所有人格共用）。" +
                "⇒ 现在别假设用户是谁；也不知道该怎么称呼。"
        }
        val sb = StringBuilder("用户档案（★ 全局一份 · 所有人格共用 · **只读**，模型不能改；要改请让用户在 设置 → 用户档案 里改）：\n")
        if (p.call.isNotBlank()) sb.append("称呼：").append(p.call).append('\n')
        if (p.name.isNotBlank()) sb.append("名字：").append(p.name).append('\n')
        if (p.bio.isNotBlank()) sb.append("简介：").append(p.bio).append('\n')
        val ex = p.extras.filter { it.first.isNotBlank() }
        if (ex.isNotEmpty()) {
            sb.append("自定义条目：\n")
            ex.forEach { (k, v) -> sb.append("  · ").append(k).append("：").append(v).append('\n') }
        }
        sb.append("头像：").append(if (avatarFile(p) != null) "已设（本地图，✗ 不上传）" else "未设")
        return sb.toString().trimEnd()
    }

    /** 一行 dump（设置页 / 钩子共用；如实） */
    fun dumpLine(): String {
        val p = get()
        return "名字=${p.name.ifBlank { "（空）" }} ｜ 称呼=${p.call.ifBlank { "（空）" }} ｜ 头像=" +
            (if (avatarFile(p) != null) "有" else "无") + " ｜ 简介=${if (p.bio.isBlank()) "（空）" else "${p.bio.length} 字"} ｜ 自定义条目=${p.extras.size}｜ 全局一份（✗ 不绑人格）"
    }

    // ---------------- 备份 / 还原 ----------------

    fun toJson(): JSONObject {
        val p = get()
        return JSONObject().apply {
            put("name", p.name); put("call", p.call); put("bio", p.bio)
            put("extras", JSONArray().apply {
                p.extras.forEach { (k, v) -> put(JSONObject().apply { put("k", k); put("v", v) }) }
            })
            put("hasAvatar", avatarFile(p) != null)
        }
    }

    /** 档案是否"有内容"（备份计数用） */
    fun jsonHasContent(o: JSONObject?): Boolean {
        if (o == null) return false
        if (o.optString("name").isNotBlank() || o.optString("call").isNotBlank() || o.optString("bio").isNotBlank()) return true
        if (o.optBoolean("hasAvatar", false)) return true
        val ex = o.optJSONArray("extras") ?: return false
        for (i in 0 until ex.length()) {
            val e = ex.optJSONObject(i) ?: continue
            if (e.optString("k").isNotBlank() || e.optString("v").isNotBlank()) return true
        }
        return false
    }

    /**
     * 从备份 JSON 还原。
     * @param avatarBytes 头像原图字节（包里的 `profile/avatar`；可为 null）
     * @param replace true = **全量替换**（先清旧的）；false = **只在本地空档时填**（合并模式，✗ 不覆盖用户现有档案）
     * @return 是否真的写了
     */
    fun fromJson(c: Context, o: JSONObject, avatarBytes: ByteArray?, replace: Boolean): Boolean {
        if (!replace && !get().isEmpty) return false     // 合并：本地已有档案 ⇒ 不动
        val extras = mutableListOf<Pair<String, String>>()
        o.optJSONArray("extras")?.let { a ->
            for (i in 0 until a.length()) {
                val e = a.optJSONObject(i) ?: continue
                extras += (e.optString("k") to e.optString("v"))
            }
        }
        val old = get().avatarPath
        var avatarPath = ""
        if (avatarBytes != null && avatarBytes.isNotEmpty()) {
            val dir = avatarDir(c)
            val f = File(dir, "avatar-" + System.currentTimeMillis() + "." + guessExt(null, avatarBytes))
            runCatching { f.writeBytes(avatarBytes); avatarPath = f.absolutePath }
        }
        save(UserProfile(o.optString("name"), o.optString("call"), avatarPath, o.optString("bio"), extras))
        if (avatarPath.isNotBlank() && old.isNotBlank() && old != avatarPath) {
            runCatching { File(old).takeIf { it.isFile }?.delete() }
        }
        return true
    }

    // ---------------- 内部 ----------------

    private fun oneLine(s: String, max: Int): String {
        val t = s.replace(Regex("[\\r\\n\\t]+"), " ").trim()
        return if (t.length > max) t.take(max) + "…" else t
    }

    private fun parseExtras(raw: String): List<Pair<String, String>> = runCatching {
        val a = JSONArray(raw)
        (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            (o.optString("k")) to (o.optString("v"))
        }
    }.getOrDefault(emptyList())

    private fun extrasJson(list: List<Pair<String, String>>): String {
        val a = JSONArray()
        list.forEach { (k, v) -> a.put(JSONObject().apply { put("k", k); put("v", v) }) }
        return a.toString()
    }

    /** 认图片类型（mime 优先，其次魔数）—— 只用于给头像文件起个后缀，不解析图像 */
    private fun guessExt(mime: String?, bytes: ByteArray): String {
        val m = mime?.lowercase().orEmpty()
        if (m.contains("png")) return "png"
        if (m.contains("webp")) return "webp"
        if (m.contains("gif")) return "gif"
        if (m.contains("jpeg") || m.contains("jpg")) return "jpg"
        if (bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte()) return "png"
        if (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) return "jpg"
        if (bytes.size >= 12 && bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte()) return "webp"
        return "img"
    }
}
