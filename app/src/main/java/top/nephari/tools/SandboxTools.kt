package top.nephari.tools

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * SandboxTools —— 沙盒里"自己加的工具"自动注册进模型（2026-11-27，作者拍板「这个方案很好」）
 *
 * ■ 想解决的问题
 *   往沙盒里加一个能力（装个包 + 写个脚本）本来**不需要重编 APK**，但模型不知道那脚本存在，
 *   每次都得人在提示词里写一句或者临时问一句。这里把「发现 → 注入 → 执行」做掉：
 *   往 `<rootfs>/usr/local/share/nephari/tools/<名字>/tool.json` 放一张清单，下次开会话它就
 *   作为一个正常工具出现在模型的候选里，跟 `local_*` 平级。
 *
 * ■ 清单格式（v1，字段少而硬）
 * ```json
 * {
 *   "name": "sx_wordcount",              // 模型看到的名字；^[a-z][a-z0-9_]{2,40}$，不能撞内置工具
 *   "title": "字数统计",                  // 给人看的短名（工具卡上显示）
 *   "description": "统计一段文字的字数/行数…（写清什么时候该用它）",
 *   "params": { "type": "object", "properties": { "text": {"type":"string"} }, "required": ["text"] },
 *   "exec": "/usr/local/bin/wordcount.sh",   // ★ 参数以 **JSON 从 stdin** 喂进去；脚本自己用 jq 取
 *   "output": "text",                    // text | table | chart | image（v1 只用于卡片提示，不影响执行）
 *   "timeoutMs": 20000                   // 可选，默认 20s，上限 120s
 * }
 * ```
 * 约定：**stdout 就是给模型看的结果**；要出图就自己打印 ```mermaid / ```echarts 围栏
 * （气泡那边 RichBody 会直接渲染成图，无需 App 改代码）。stderr 会附在结果后面，方便排错。
 *
 * ■ 为什么不多加一层权限
 *   沙盒本来就是 root、本来就能通过 `sandbox_exec` 跑任意命令 ⇒ 注册工具**没有新增攻击面**
 *   （走的还是同一条 ExecTool 通路）。所以这里只受"沙盒可用 / exec 档位"这一个总闸管。
 *
 * ■ 缓存
 *   按目录 mtime 失效；换底座（rootfs 重解）自然就失效了。发现失败一律**静默降级**成空列表
 *   —— 一个坏清单不能把整轮工具注册搞挂。
 */
object SandboxTools {

    private const val TAG = "NephariSandboxTools"
    private const val MANIFEST = "tool.json"
    private const val DEFAULT_TIMEOUT = 20_000
    private const val MAX_TIMEOUT = 120_000
    private val NAME_RE = Regex("^[a-z][a-z0-9_]{2,40}$")

    /** 保留名：不许沙盒工具抢（内置工具 + 记忆工具 + 宿主域系列） */
    private val RESERVED = setOf(
        "sandbox_exec", "sandbox_status", "usage", "compress_history", "web_search", "use_skill",
        "user_profile_get", "memory_write", "memory_search", "memory_read", "memory_update",
        "memory_delete", "memory_share", "memory_unshare", "memory_edit_source",
        // ★★ 2026-12-05：会话检索（模型内置，✗ 不许沙盒工具同名抢）
        "history_search", "history_read", "history_note",
    )
    private val RESERVED_PREFIX = listOf("host_", "ui_", "local_")

    data class Def(
        val name: String,
        val title: String,
        val desc: String,
        val params: JSONObject,
        val exec: String,
        val output: String,
        val timeoutMs: Int,
    )

    @Volatile private var cache: List<Def> = emptyList()
    @Volatile private var cacheKey: String = ""

    fun toolsDir(): File? {
        val ctx = ExecTool.contextOrNull() ?: return null
        return File(top.nephari.bootstrap.EnvInstaller.rootfsDir(ctx), "usr/local/share/nephari/tools")
    }

    /** 扫描并在 mtime 变化时重建缓存 */
    fun discover(): List<Def> {
        val dir = toolsDir() ?: return emptyList()
        val key = "${dir.absolutePath}:${dir.lastModified()}:${dir.list()?.size ?: -1}"
        if (key == cacheKey) return cache
        val out = ArrayList<Def>()
        runCatching {
            if (dir.isDirectory) {
                dir.listFiles()?.sortedBy { it.name }?.forEach { sub ->
                    val f = File(sub, MANIFEST)
                    if (!f.isFile) return@forEach
                    val d = runCatching { parse(f, sub.name) }.getOrNull()
                    if (d == null) {
                        Log.w(TAG, "清单不合法，跳过：${f.absolutePath}")
                    } else {
                        out += d
                    }
                }
            }
        }.onFailure { Log.w(TAG, "扫描失败：${it.message}") }
        cache = out
        cacheKey = key
        if (out.isNotEmpty()) Log.i(TAG, "沙盒工具 ${out.size} 个：${out.joinToString("、") { it.name }}")
        return out
    }

    private fun parse(f: File, dirName: String): Def? {
        val o = JSONObject(f.readText())
        val name = o.optString("name").trim()
        val exec = o.optString("exec").trim()
        if (!NAME_RE.matches(name)) return null
        if (name in RESERVED || RESERVED_PREFIX.any { name.startsWith(it) }) return null
        if (exec.isBlank()) return null
        val params = o.optJSONObject("params") ?: JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject())
            put("required", JSONArray())
        }
        return Def(
            name = name,
            title = o.optString("title").ifBlank { dirName },
            desc = o.optString("description").ifBlank { o.optString("title", name) },
            params = params,
            exec = exec,
            output = o.optString("output", "text").lowercase(),
            timeoutMs = o.optInt("timeoutMs", DEFAULT_TIMEOUT).coerceIn(1_000, MAX_TIMEOUT),
        )
    }

    /** 给模型的 OpenAI 兼容声明（挂到 ToolRegistry.declarations 后面） */
    fun declarations(): JSONArray {
        val arr = JSONArray()
        discover().forEach { d ->
            arr.put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", d.name)
                    put(
                        "description",
                        "【沙盒工具·${d.title}】${d.desc}" +
                            "（用户装在沙盒里的脚本，跑在 Debian 沙盒内、只影响沙盒）",
                    )
                    put("parameters", d.params)
                })
            })
        }
        return arr
    }

    fun find(name: String): Def? = discover().firstOrNull { it.name == name }

    /**
     * 执行：参数整包 JSON 从 **stdin** 喂给脚本。
     * 用 `printf '%s'` 而不是 `echo`（echo 会吃掉反斜杠、加换行，JSON 里有转义符号就坏）。
     */
    fun run(d: Def, argsJson: String?): String {
        val payload = argsJson?.trim()?.takeIf { it.isNotEmpty() } ?: "{}"
        if (!runCatching { JSONObject(payload) }.isSuccess) {
            return "参数不是合法 JSON 对象 ⇒ 没执行。收到的：${payload.take(200)}"
        }
        val cmd = "printf '%s' ${shq(payload)} | (${d.exec}) 2>&1"
        val r = runCatching { ExecTool.run(cmd) }.getOrElse {
            return "沙盒工具 ${d.name} 启动失败：${it.message}"
        }
        val out = r.output.trim()
        val head = buildString {
            if (r.timedOut) append("（超时 ${d.timeoutMs}ms 被杀）")
            if (r.exitCode != 0) append("exit=${r.exitCode}\n")
        }
        val body = out.ifBlank { "（没有任何输出）" }
        // ★ 只把脚本输出交给模型/气泡；图表围栏原样透传 ⇒ RichBody 直接渲染
        return if (head.isBlank()) body else head + body
    }

    /** POSIX 单引号转义 */
    private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** 换底座 / 用户手动改了清单时清缓存（EnvInstaller 重解后可调） */
    fun invalidate() {
        cacheKey = ""
        cache = emptyList()
    }
}
