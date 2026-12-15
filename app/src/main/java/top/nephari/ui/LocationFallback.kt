package top.nephari.ui

import android.annotation.SuppressLint
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.ui.NephButton as Button
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import top.nephari.ui.NephAlertDialog as AlertDialog
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * ★★ r293（P2）：**地图点选** —— ✗ 不依赖定位权限，纯网络（OSM 瓦片 ＋ Leaflet）点一个点。
 *
 * 口径：
 *   · 点一下地图 ⇒ 落一个标记 ⇒ 回传经纬度（再逆地理编码出地名 ⇒ 位置卡片）
 *   · ★ 没有 WebView / 没网时 ⇒ 退回**手填经纬度**（依然出卡片，✗ 不依赖定位权限）
 *   · ✗ 不申请定位权限；✗ 不上报；只取用户点的那一个点
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun LocationMapPicker(
    onDismiss: () -> Unit,
    onPick: (Double, Double) -> Unit,
) {
    var picked by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var manual by remember { mutableStateOf(false) }
    var ok by remember { mutableStateOf(true) }   // WebView 能否渲染

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("地图选点", style = Neph.type.h1) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "· 无需定位权限：在地图上点击目标位置即可\n" +
                        "· 若地图无法加载（无网络或系统 WebView 异常），可使用下方「手动输入经纬度」",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
                Spacer(Modifier.height(8.dp))
                if (ok) {
                    AndroidView(
                        modifier = Modifier.fillMaxWidth().height(280.dp),
                        factory = { c ->
                            WebView(c).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                webViewClient = object : WebViewClient() {
                                    override fun onReceivedError(
                                        view: WebView?, request: android.webkit.WebResourceRequest?, error: android.webkit.WebResourceError?,
                                    ) { ok = false }
                                }
                                addJavascriptInterface(object {
                                    @JavascriptInterface
                                    fun picked(lat: Double, lon: Double) { picked = lat to lon }
                                }, "AndroidPicked")
                                loadDataWithBaseURL(
                                    "https://localhost/",
                                    MAP_HTML,
                                    "text/html", "UTF-8", null,
                                )
                            }
                        },
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    picked?.let { "已选：${"%.5f".format(it.first)}, ${"%.5f".format(it.second)}" }
                        ?: "（还没点）",
                    style = Neph.type.bodyStrong,
                )
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = { manual = !manual }) {
                    Text(if (manual) "收起手填经纬度" else "手填经纬度…")
                }
                if (manual) {
                    var latS by remember { mutableStateOf("") }
                    var lonS by remember { mutableStateOf("") }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = latS, onValueChange = { latS = it },
                            label = { Text("纬度") }, singleLine = true, modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = lonS, onValueChange = { lonS = it },
                            label = { Text("经度") }, singleLine = true, modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    TextButton(
                        enabled = latS.toDoubleOrNull() != null && lonS.toDoubleOrNull() != null,
                        onClick = { picked = latS.toDouble() to lonS.toDouble() },
                    ) { Text("用这组坐标") }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = picked != null, onClick = { picked?.let { onPick(it.first, it.second) } }) { Text("出卡片") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private const val MAP_HTML = """
<!DOCTYPE html><html><head>
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<link rel="stylesheet" href="https://unpkg.com/leaflet@1.9.4/dist/leaflet.css"/>
<script src="https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"></script>
<style>html,body,#m{height:100%;margin:0}</style>
</head><body><div id="m"></div>
<script>
var map = L.map('m').setView([34.62, 112.45], 11);
L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', {maxZoom:19, attribution:'OSM'}).addTo(map);
var marker = null;
map.on('click', function(e){
  if (marker) { marker.setLatLng(e.latlng); } else { marker = L.marker(e.latlng).addTo(map); }
  if (window.AndroidPicked) { AndroidPicked.picked(e.latlng.lat, e.latlng.lng); }
});
</script></body></html>
"""
