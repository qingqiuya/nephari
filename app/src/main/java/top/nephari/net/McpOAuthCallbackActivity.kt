package top.nephari.net

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.Toast

/**
 * ★★ 2026-10-17（MCP OAuth）：授权回调落点 —— `nephari://mcp/oauth?code=…&state=…`
 *
 * 没有界面：拿到 code 就换 token（[McpOAuth.complete]），存进保险柜，弹一句结果就关。
 * ★ 失败原因**如实弹出来**（state 不匹配 / 服务器报错 / 没有进行中的授权）。
 */
class McpOAuthCallbackActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val u = intent?.data
        val code = u?.getQueryParameter("code").orEmpty()
        val state = u?.getQueryParameter("state").orEmpty()
        val err = u?.getQueryParameter("error")
        val note = when {
            !err.isNullOrBlank() -> "授权被服务器拒绝：$err"
            code.isBlank() -> "回调里没有 code（${u ?: "无 data"}）"
            else -> McpOAuth.complete(this, code, state)
        }
        Log.i("NephosMcpOAuth", note)
        runCatching { Toast.makeText(this, note, Toast.LENGTH_LONG).show() }
        finish()
    }
}
