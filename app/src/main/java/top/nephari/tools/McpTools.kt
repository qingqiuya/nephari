package top.nephari.tools

import org.json.JSONArray
import org.json.JSONObject
import top.nephari.data.McpRepo
import top.nephari.net.McpClient

/**
 * ★★ r236（乙-47）：**MCP 工具桥** —— 把外部 MCP 服务器发现的工具接进现有工具调用链。
 *
 * 口径（任务卡）：
 *   · ★ 把 MCP 工具当作**可调用工具**接进现有链路（声明 + 派发**同一处**，✗ 不旁路）
 *   · ★ 调用要**知情**：暴露名 = `mcp__<serverId>__<tool>` ⇒ 界面上能一眼看出「这是 MCP 工具 X」
 *   · ★ 失败/超时 ⇒ **明确提示**（✗ 不许假装成功）
 *   · ★ 只连用户**显式添加**的服务器；✗ 不内置任何
 *
 * 声明来源 = **库里缓存的 tools/list**（连接时落库）⇒ 模型轮里**不发网络请求**（✗ 不拖慢对话）。
 */
object McpTools {

    /** ★ 2026-10-11：日志标签 —— declarations 里「读失败 / 跳过坏工具」都要**记账**（✗ 不静默） */
    private const val TAG = "NephariMcp"

    /** 供模型看的工具声明（★ 每个「启用」服务器上的每个工具一条） */
    fun declarations(): JSONArray {
        val arr = JSONArray()
        // ★ 2026-10-11：`runCatching` **挪进循环体** —— 原来它包住整个 forEach，
        //   中途一抛就静默丢掉**后面所有**工具（清单 #5，见 内部设计文档）。
        //   现在只跳过出问题的那一条，并把条数**如实记下来**（✗ 不静默）。
        val all = runCatching { McpRepo.enabledTools() }.getOrElse {
            android.util.Log.w(TAG, "declarations: enabledTools() 读失败：${it.javaClass.simpleName}：${it.message}")
            return arr
        }
        var skipped = 0
        all.forEach { (server, tool, exposed) ->
            runCatching {
                val props = runCatching { JSONObject(tool.inputSchema).optJSONObject("properties") }
                    .getOrNull() ?: JSONObject()
                val required = runCatching { JSONObject(tool.inputSchema).optJSONArray("required") }
                    .getOrNull() ?: JSONArray()
                arr.put(JSONObject().apply {
                    put("type", "function")
                    put("function", JSONObject().apply {
                        put("name", exposed)
                        // ★ 知情标注：描述里明确「MCP 工具 · 来自服务器 X」，✗ 不伪装成本地工具
                        put(
                            "description",
                            "【MCP 工具】来自 MCP 服务器「${server.name}」" +
                                (if (server.url.isNotBlank()) "（${server.url}）" else "") +
                                if (tool.description.isNotBlank()) "：${tool.description}" else "",
                        )
                        put("parameters", JSONObject().apply {
                            put("type", "object")
                            put("properties", props)
                            put("required", required)
                        })
                    })
                })
            }.onFailure {
                skipped++
                android.util.Log.w(TAG, "declarations: 跳过坏工具 $exposed —— ${it.javaClass.simpleName}：${it.message}")
            }
        }
        if (skipped > 0) {
            android.util.Log.w(TAG, "declarations: 共跳过 $skipped 个坏工具（其余 ${arr.length()} 条正常）")
        }
        return arr
    }


    /**
     * ★★ 2026-10-17（MCP OAuth）：按服务器配置造一个客户端 —— **唯一出处**。
     *   · authKind=oauth ⇒ token 从保险柜的 mcp_oauth_<id> 取；401 时自动刷新
     *   · 其它 ⇒ 老路径（手填 token），行为一字不变
     */
    internal fun clientFor(server: McpRepo.Server): McpClient {
        val manual = top.nephari.security.SecretStore.get(McpRepo.tokenKey(server.id))
        return if (server.authKind == top.nephari.net.McpOAuth.AUTH_OAUTH) {
            McpClient(
                server.url, manual, server.authKind, server.authHeader, server.transport,
                onRefreshToken = { top.nephari.net.McpOAuth.refresh(server.id) },
            ).also { it.oauthAccess = top.nephari.net.McpOAuth.accessToken(server.id) }
        } else {
            McpClient(server.url, manual, server.authKind, server.authHeader, server.transport)
        }
    }

    /** 已暴露的 MCP 工具名（派发校验用） */
    fun names(): Set<String> {
        val out = mutableSetOf<String>()
        runCatching { McpRepo.enabledTools().forEach { out += it.third } }
        return out
    }

    /**
     * 派发一次 MCP 工具调用。★ 永远返回**文本**（成功=内容；失败=可读错误原文）。
     * @param exposed `mcp__<sid>__<tool>`
     */
    fun run(exposed: String, argsJson: String?): String {
        val (sid, toolName) = McpRepo.parseExposedName(exposed) ?: return "MCP 工具名无法解析：$exposed"
        val server = McpRepo.get(sid) ?: return "MCP 服务器不存在（id=$sid）—— 可能已被删除"
        if (!server.enabled) return "MCP 工具不可用：服务器「${server.name}」已停用（到 设置 → MCP 服务器 里启用）"
        val client = clientFor(server)
        return try {
            client.callTool(toolName, argsJson)
        } catch (e: Exception) {
            "MCP 工具调用异常：${e.javaClass.simpleName}：${e.message}"
        }
    }

    /**
     * 连一次 + 落库状态（★ 唯一出处 —— UI「测试连接」与钩子共用）。
     * ★ 成功 ⇒ 缓存 tools/list + 状态 connected；失败 ⇒ 存下失败原因（✗ 不静默）。
     */
    fun connect(id: Long): McpRepo.Server? {
        val server = McpRepo.get(id) ?: return null
        McpRepo.setStatus(id, "connecting", "正在连接…")
        val client = clientFor(server)
        val p = client.probe()
        if (p.ok) {
            McpRepo.markConnected(id, p.toolsJson)
            return McpRepo.get(id)
        } else {
            // ★ 旧式 HTTP+SSE 兜底（streamable 不通过时再试一次）
            var err = p.err
            if (server.transport != "streamable") {
                val leg = client.legacySseCall("tools/list", JSONObject())
                if (leg.ok) {
                    val tools = leg.result?.optJSONArray("tools") ?: JSONArray()
                    McpRepo.markConnected(id, tools.toString())
                    return McpRepo.get(id)
                }
                err = "$err ／ 旧SSE：${leg.err}"
            }
            McpRepo.markFailed(id, err)
            return null
        }
    }
}
