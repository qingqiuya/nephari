package top.nephari.ui

import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.File

/**
 * ★★ 视频块 — 2026-12-05（生视频 `video_gen` 的落点，也是聊天里 `![说明](…mp4)` 的渲染处）
 *
 * 口径：
 *   · 与图片/音频**同一条语法**：独立成行的 `![说明](来源)`，按扩展名分流（见 `MediaCatalog.mediaKindOfPath`）；
 *   · 来源白名单：App 自己目录（filesDir / cacheDir / externalFilesDir）里的文件、`content://`、`http(s)://`；
 *     ✗ 任意路径不读（与 `ChatImage.resolve` 同一条底线，只是上限放宽到视频）；
 *   · 播放器用系统 `VideoView`（不引 ExoPlayer：APK 已经 230MB，别为一段视频再加依赖）；
 *   · 默认不自动播 —— 盖一个 ▶，点一下才响；点画面出系统控件（进度/暂停/全屏）。
 *
 * 为什么不做自动播放：聊天里滚过去就播 = 偷流量 + 突然出声，还容易被当成 bug。
 */
@Composable
fun VideoBlock(
    spec: String,
    alt: String = "",
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val loc = remember(spec) { resolveVideo(ctx, spec) }
    val vv = remember(spec) { mutableStateOf<VideoView?>(null) }
    var started by remember(spec) { mutableStateOf(false) }
    var err by remember(spec) { mutableStateOf("") }

    DisposableEffect(spec) {
        onDispose { runCatching { vv.value?.stopPlayback() } }
    }
    // 换一块/离开时把上一支停掉（同一 spec 重进不复位，滚动回来还是原状）
    LaunchedEffect(loc.uri) { started = false }

    Column(modifier.fillMaxWidth()) {
        if (loc.uri == null) {
            Box(
                Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                    .clip(MaterialTheme.shapes.medium)
                    .background(Neph.colors.surfaceSunken),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    loc.why.ifBlank { "视频读不出来" },
                    style = Neph.type.label, color = Neph.colors.muted,
                    modifier = Modifier.padding(16.dp),
                )
            }
        } else {
            Box(
                Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                    .clip(MaterialTheme.shapes.medium)
                    .background(MaterialTheme.colorScheme.scrim),
            ) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { c ->
                        val v = VideoView(c)
                        val mc = MediaController(c).also { it.setAnchorView(v) }
                        v.setMediaController(mc)
                        runCatching { v.setVideoURI(loc.uri) }
                        v.setOnErrorListener { _, what, extra ->
                            err = "播放失败（code $what/$extra）—— 文件可能损坏或容器不受支持"
                            true
                        }
                        vv.value = v
                        v
                    },
                    update = { v ->
                        vv.value = v
                    },
                )
                if (!started && err.isBlank()) {
                    Box(
                        Modifier.fillMaxSize().clickable {
                            runCatching { vv.value?.start() }
                            started = true
                        },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.size(56.dp).clip(CircleShape)
                                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.55f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = "播放", tint = Neph.colors.onPrimary,
                                modifier = Modifier.size(34.dp))
                        }
                    }
                }
            }
            val line = buildString {
                if (alt.isNotBlank()) append(alt)
                if (loc.remote) {
                    if (isNotEmpty()) append(" · ")
                    append("在线视频（需联网）")
                }
            }
            if (err.isNotBlank()) {
                Text(err, style = Neph.type.label, color = Neph.colors.danger,
                    modifier = Modifier.padding(top = 4.dp))
            } else if (line.isNotBlank()) {
                Text(line, style = Neph.type.label, color = Neph.colors.muted,
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            }
        }
    }
}

/** 视频扩展名判定（与 `MediaCatalog` 同一处口径，别在这儿再列一遍） */
object VideoKind {
    fun isVideo(spec: String): Boolean =
        top.nephari.data.mediaKindOfPath(spec) == top.nephari.data.MediaKind.VIDEO
}

/** 解析结果：uri = null 时 [why] 说人话 */
private class VideoLoc(val uri: Uri?, val why: String = "", val remote: Boolean = false)

/** 视频来源解析（白名单：App 目录 / content:// / http(s)）—— 单个文件上限 512MB */
private fun resolveVideo(ctx: android.content.Context, raw: String): VideoLoc {
    val spec = raw.trim().trim('<', '>')
    if (spec.isBlank()) return VideoLoc(null, "视频地址是空的")
    if (spec.startsWith("data:", true)) return VideoLoc(null, "视频不走 data URI（太大）")
    if (spec.startsWith("content://", true)) {
        return runCatching { VideoLoc(Uri.parse(spec)) }.getOrElse { VideoLoc(null, "content 地址认不出") }
    }
    if (spec.startsWith("http://", true) || spec.startsWith("https://", true)) {
        return VideoLoc(Uri.parse(spec), remote = true)
    }
    val path = if (spec.startsWith("file://", true)) {
        runCatching { Uri.parse(spec).path }.getOrNull().orEmpty()
    } else spec
    val f = runCatching { File(path).canonicalFile }.getOrNull()
        ?: return VideoLoc(null, "路径认不出：$path")
    val roots = listOfNotNull(
        runCatching { ctx.filesDir }.getOrNull(),
        runCatching { ctx.cacheDir }.getOrNull(),
        runCatching { ctx.getExternalFilesDir(null) }.getOrNull(),
    ).mapNotNull { r -> runCatching { r.canonicalPath }.getOrNull() }
    val p = runCatching { f.canonicalPath }.getOrNull() ?: return VideoLoc(null, "路径认不出")
    if (roots.none { p == it || p.startsWith(it + File.separator) }) {
        return VideoLoc(null, "只允许 App 自己目录下的视频（拒绝：$path）")
    }
    if (!f.isFile) return VideoLoc(null, "文件不在：$path")
    if (f.length() > 512L * 1024 * 1024) return VideoLoc(null, "视频太大（${f.length() / 1024 / 1024}MB > 512MB）")
    return VideoLoc(Uri.fromFile(f))
}
