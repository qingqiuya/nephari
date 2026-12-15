package top.nephari.ui

import android.annotation.SuppressLint
import android.graphics.Color as AColor
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject

/**
 * ChartView —— 把模型写的图表代码画出来（2026-11-27，参做法）
 *
 * 路线：**本地 WebView + 打包进 assets 的 JS**（`mermaid.min.js` + `echarts.min.js`），
 * 全程离线、禁网、禁脚本逃逸。为什么不自己用 Compose 画：mermaid 那套流程图/时序图/甘特图
 * 自己实现是造轮子，而 echarts 的坐标系更是几个月起步；WebView 一次解决。
 *
 * 三个坑（都在这里处理）：
 *  ① **高度**：WebView 不知道自己内容多高 ⇒ 模板里 ResizeObserver 回报 scrollHeight，
 *     再 `Modifier.height(px.dp)` 撑开。不处理就是 0 高白屏（顶到屏幕底）。
 *  ② **失败降级**：模型写错语法是常态 ⇒ JS 的 onerror / 渲染异常通过 `AndroidChart.fail()` 回来，
 *     这里退回"原始代码 + 红色提示"，绝不留白。
 *  ③ **生命周期**：`AndroidView` 在 LazyColumn 里会被回收 ⇒ `DisposableEffect` 里 destroy，
 *     否则滑一屏漏一堆 WebView。
 *
 * 安全：`allowFileAccess` 只为读 `file:///android_asset/chart/` 下的资源，
 * `blockNetworkLoads=true`（一个外部请求都发不出去）、DOM storage 关、
 * `allowFileAccessFromFileURLs` / `allowUniversalAccessFromFileURLs` 全关、
 * mermaid 用 `securityLevel: 'strict'`。
 */
@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
fun ChartView(kind: String, code: String, modifier: Modifier = Modifier) {
    val cs = MaterialTheme.colorScheme
    var heightPx by remember(code, kind) { mutableIntStateOf(220) }
    var failed by remember(code, kind) { mutableStateOf<String?>(null) }
    var reported by remember(code, kind) { mutableStateOf(false) }
    var manualHint by remember(code, kind) { mutableStateOf<String?>(null) }
    var autoTried by remember(code, kind) { mutableStateOf(false) }
    var wv by remember { mutableStateOf<WebView?>(null) }

    val ctx = androidx.compose.ui.platform.LocalContext.current
    val danger = Neph.colors.danger
    val html = remember(kind, code, cs.onSurface, cs.primary, cs.surfaceVariant, danger) {
        val tpl = runCatching {
            ctx.assets.open("chart/chart.html").bufferedReader().use { it.readText() }
        }.getOrNull()
        if (tpl == null) "<html><body style=\"color:${hex(danger)}\">图表模板丢失</body></html>"
        else fillTemplate(tpl, kind, code, cs.onSurface, cs.primary, cs.surfaceVariant, danger)
    }

    // ★ 渲染失败 ⇒ 退回原始代码（用户至少还能看到内容、复制走）
    if (failed != null) {
        androidx.compose.foundation.layout.Column(modifier.fillMaxWidth()) {
            Text(
                "⚠ 图表渲染失败：${failed}",
                style = Neph.type.label,
                color = danger,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            )
            Text(
                manualHint ?: if (autoTried) "已自动让 AI 重画一次 · 还没好的话点这里再来" else "点这里让 AI 重画",
                style = Neph.type.body,
                color = cs.primary,
                modifier = Modifier
                    .padding(horizontal = 4.dp, vertical = 4.dp)
                    .clickable {
                        val ok = ChartFailBus.requestManual(kind, code, failed ?: "")
                        manualHint = if (ok) "已经再问一次了…" else "同一张图最多重画 3 次，别再点了"
                    },
            )
            CodeBlock(lang = kind, code = code, closed = true)
        }
        return
    }

    AndroidView(
        modifier = modifier
            .fillMaxWidth()
            .height(heightPx.dp),
        factory = { ctx ->
            WebView(ctx).apply {
                setBackgroundColor(AColor.TRANSPARENT)
                settings.javaScriptEnabled = true
                settings.allowFileAccess = true                       // 读 assets 里的 JS
                settings.allowContentAccess = false
                settings.blockNetworkLoads = true                     // ★ 禁网
                settings.domStorageEnabled = false
                @Suppress("DEPRECATION")
                settings.allowFileAccessFromFileURLs = false
                @Suppress("DEPRECATION")
                settings.allowUniversalAccessFromFileURLs = false
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                overScrollMode = WebView.OVER_SCROLL_NEVER
                isNestedScrollingEnabled = false                      // 滚动交给外层 LazyColumn
                webViewClient = WebViewClient()
                addJavascriptInterface(object {
                    @JavascriptInterface
                    fun height(px: Int) {
                        post { if (px > 0) heightPx = px }
                    }

                    @JavascriptInterface
                    fun fail(msg: String) {
                        post {
                            failed = msg.take(200)
                            if (!reported) {
                                reported = true
                                autoTried = ChartFailBus.requestAuto(kind, code, msg.take(300))
                            }
                        }
                    }
                }, "AndroidChart")
                loadDataWithBaseURL(
                    "file:///android_asset/chart/",
                    html,
                    "text/html",
                    "utf-8",
                    null,
                )
                wv = this
            }
        },
        update = { view -> if (view.tag != code) { view.tag = code } },
    )

    DisposableEffect(Unit) {
        onDispose {
            wv?.let {
                it.stopLoading()
                it.loadUrl("about:blank")
                it.destroy()
            }
            wv = null
        }
    }
}

/** 把模板里的占位符换成这次要画的东西（JSON 转义走 org.json，别手拼） */
private fun fillTemplate(
    tpl: String,
    kind: String,
    code: String,
    fg: androidx.compose.ui.graphics.Color,
    primary: androidx.compose.ui.graphics.Color,
    grid: androidx.compose.ui.graphics.Color,
    danger: androidx.compose.ui.graphics.Color,
): String {
    val fgHex = hex(fg)
    val prHex = hex(primary)
    val grHex = hex(grid)
    val codeJson = JSONObject.quote(code)
    return tpl
        .replace("__KIND__", kind)
        .replace("__CODE_JSON__", codeJson)
        .replace("__FG__", fgHex)
        .replace("__PRIMARY__", prHex)
        .replace("__GRID__", grHex)
        .replace("__ERR__", hex(danger))
}

private fun hex(c: androidx.compose.ui.graphics.Color): String =
    String.format("#%06X", 0xFFFFFF and c.toArgb())
