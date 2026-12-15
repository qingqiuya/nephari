package top.nephari.tools

import org.json.JSONArray
import org.json.JSONObject
import top.nephari.data.PersonaStore
import top.nephari.data.SkillFs
import top.nephari.data.SkillRepo

/**
 * ★★ r293（P1 · 技能目录版）：给模型的 **`use_skill(name, path?)`** 工具 ＋ system 里的 `<available_skills>`。
 *
 * 口径：
 *   · system prompt 里**只列**「技能名 ＋ 描述」（`<available_skills>`）—— ✗ 不把正文塞进 system
 *   · 模型**按需**调 `use_skill` 取正文；`path` 只认 **SKILL.md 里链接给出的相对路径**（✗ 不许猜）
 *   · ★ 只列**当前人格已启用**的技能（挂到「人格」上 · 默认关）
 */
object SkillUse {

    private fun activePersona(): Long = runCatching { PersonaStore.activeId() }.getOrDefault(0L)

    /** 当前人格可用（已启用 ∩ 磁盘还在）的技能 */
    fun available(): List<SkillRepo.Skill> = runCatching { SkillRepo.availableFor(activePersona()) }.getOrDefault(emptyList())

    /** system 里的 `<available_skills>` 段（空 ⇒ ""） */
    fun systemBlock(): String {
        val list = available()
        if (list.isEmpty()) return ""
        return buildString {
            append("**技能（Skills）**\n")
            append("你有一批可按需加载的技能。当用户的请求匹配某个技能时，用 `use_skill` 工具把它的指令取回来。\n")
            append("<available_skills>\n")
            list.forEach {
                append("  <skill>\n")
                append("    <name>").append(it.name).append("</name>\n")
                append("    <description>").append(it.description.replace("\n", " ")).append("</description>\n")
                append("  </skill>\n")
            }
            append("</available_skills>")
        }
    }

    /** `use_skill` 的工具声明（无可用技能 ⇒ null ⇒ 不注册） */
    fun declare(): JSONObject? {
        if (available().isEmpty()) return null
        return JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", "use_skill")
                put("description",
                    "加载某个技能的指令（按需）。当用户的请求匹配 <available_skills> 里的某个技能时调它。" +
                        "省略 path ⇒ 返回该技能的 SKILL.md 正文（指令）；" +
                        "带 path ⇒ 读技能目录里的某个附带文件（★ path 只能用 SKILL.md 正文里链接给出的相对路径，✗ 别猜）。")
                put("parameters", JSONObject().apply {
                    put("type", "object")
                    put("properties", JSONObject().apply {
                        put("name", JSONObject().apply {
                            put("type", "string"); put("description", "技能名（<available_skills> 里的 name）")
                        })
                        put("path", JSONObject().apply {
                            put("type", "string"); put("description", "可选：技能目录内的相对路径（只在 SKILL.md 正文的链接里出现过的）。省略 ⇒ 返回 SKILL.md 正文。")
                        })
                    })
                    put("required", JSONArray(listOf("name")))
                })
            })
        }
    }

    /** 派发（唯一入口）。失败一律**如实**回原因。 */
    fun run(argsJson: String?): String {
        val o = try { JSONObject(argsJson ?: "{}") } catch (_: Exception) { JSONObject() }
        val name = o.optString("name").trim()
        val path = o.optString("path").trim()
        if (name.isBlank()) return "use_skill 失败：缺少参数 name（要加载哪个技能）"
        val avail = available()
        if (avail.isEmpty()) return "use_skill 失败：当前人格没有启用任何技能（到 设置 → 技能库 里给这个人格开启技能）"
        val hits = avail.filter { it.name == name }
        if (hits.isEmpty()) return "use_skill 失败：没有名为「$name」的可用技能。可用的有：${avail.joinToString("、") { it.name }}"
        if (hits.size > 1) return "use_skill 失败：有多个同名技能「$name」（${hits.size} 个）—— 请先在技能库里改成不同的名字"
        val s = hits.first()
        val dir = SkillFs.dirOf(ctxOrNull()!!, s.dirName) ?: return "use_skill 失败：技能「$name」的目录不在了（可能被外部删除）"
        if (path.isBlank()) {
            val md = SkillFs.readMd(dir) ?: return "use_skill 失败：技能「$name」的 SKILL.md 读不到"
            return md.body
        }
        // ★ path 只认 SKILL.md 里链接给出的相对路径
        val links = extractLinks(s.body)
        val norm = path.trimStart('/').replace('\\', '/')
        if (links.none { it.trimStart('/').replace('\\', '/') == norm }) {
            return if (links.isEmpty())
                "use_skill 失败：这个技能的 SKILL.md 里没有给出任何附带文件 —— 不接受 path（✗ 不许猜路径）。"
            else
                "use_skill 失败：`$path` 不在技能「$name」给出的链接里（✗ 不许猜）。可用的相对路径：${links.joinToString("、")}"
        }
        val target = SkillFs.resolveInside(dir, norm) ?: return "use_skill 失败：`$path` 越出了技能目录（✗ 不许 .. 逃逸）"
        if (!target.exists()) return "use_skill 失败：`$path` 不存在（链接给了但这个文件不在目录里）"
        val text = runCatching { target.readText() }.getOrElse { return "use_skill 失败：读 `$path` 出错：${it.javaClass.simpleName}" }
        return if (text.length > 200_000) text.take(200_000) + "\n…（已截断，原文件 ${text.length} 字）" else text
    }

    private fun ctxOrNull(): android.content.Context? = SkillRepo.appContext()

    /** 从正文里抽 markdown 链接的目标相对路径 */
    private fun extractLinks(body: String): List<String> {
        val out = LinkedHashSet<String>()
        Regex("\\[[^\\]]*\\]\\(([^)\\s]+)\\)").findAll(body).forEach { m ->
            val u = m.groupValues[1]
            if (!u.startsWith("http://") && !u.startsWith("https://") && !u.startsWith("#") && !u.startsWith("mailto:")) out += u
        }
        return out.toList()
    }
}
