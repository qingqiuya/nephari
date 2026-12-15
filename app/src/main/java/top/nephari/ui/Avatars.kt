package top.nephari.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.nephari.data.PersonaStore
import top.nephari.data.UserProfileStore
import java.io.File
import java.util.concurrent.Executors

/**
 * ★★ r218（乙-27 · 第 4 件）· 头像（气泡旁）
 *
 * 口径（开工单）：
 *   · 助手 ⇒ **当前人格的头像**；用户 ⇒ **用户档案头像**（r210）
 *   · ✗ 没有头像 ⇒ **默认占位**（首字母 / 默认图案），**绝不空白**
 *   · ★ ✗ 头像**不拖慢列表**：**异步解码 ＋ 内存缓存**（✗ 主线程 decodeFile）
 *   · ★ 人格头像存**本地私有目录**（照 r210 档案头像：`files/…`，✗ 不上传）
 */

/** ★ 头像解码的内存缓存（按 路径＋尺寸 作键；列表滚动靠它不卡） */
object AvatarCache {
    // 24 张够用（一屏头像数量级）；值是已按目标尺寸缩好的小图，占用很小
    private val lru = object : LruCache<String, Bitmap>(24) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }
    // ★ 单一后台线程：解码串行、不抢主线程 / 不与网络争
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "avatar-decode").apply { isDaemon = true } }

    fun get(key: String): Bitmap? = lru.get(key)
    fun peekKey(path: String, sizePx: Int): String = "$path@$sizePx"

    /** 后台解码（带 inSampleSize 缩放）—— ✗ 绝不 decodeFile 全尺寸 */
    fun loadAsync(path: String, sizePx: Int, onOk: (Bitmap) -> Unit) {
        val key = peekKey(path, sizePx)
        lru.get(key)?.let { onOk(it); return }
        io.execute {
            val bmp = runCatching { decode(path, sizePx) }.getOrNull() ?: return@execute
            lru.put(key, bmp)
            onOk(bmp)
        }
    }

    private fun decode(path: String, sizePx: Int): Bitmap? {
        val f = File(path)
        if (!f.isFile) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= sizePx && bounds.outHeight / (sample * 2) >= sizePx) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(path, opts)
    }
}

/**
 * ★ 头像路径 ⇒ 位图（**异步 ＋ 缓存**）。
 *   没有路径 / 读不出来 ⇒ null（调用方画占位）。
 */
@Composable
fun rememberAvatarBitmap(path: String?, sizePx: Int): Bitmap? {
    val p = path?.takeIf { it.isNotBlank() }
    var bmp by remember(p, sizePx) { mutableStateOf(p?.let { AvatarCache.get(AvatarCache.peekKey(it, sizePx)) }) }
    var miss by remember(p, sizePx) { mutableIntStateOf(0) }
    LaunchedEffect(p, sizePx) {
        if (p == null) { bmp = null; return@LaunchedEffect }
        if (bmp != null) return@LaunchedEffect
        // 丢到后台线程解码，回来再置状态（✗ 主线程不做 IO）
        withContext(Dispatchers.Main) {
            AvatarCache.loadAsync(p, sizePx) { got -> bmp = got; miss++ }
        }
    }
    return bmp
}

/** 首字母（中文取首字）—— 没有头像时的默认占位图案 */
fun avatarInitial(label: String?): String {
    val t = label?.trim().orEmpty()
    if (t.isEmpty()) return "?"
    val c = t.first()
    return if (c.code in 0x4E00..0x9FFF) c.toString() else c.uppercaseChar().toString()
}

/**
 * ★★ 圆形头像：有图 ⇒ 画图；没有 ⇒ **默认占位**（首字母 ＋ 主题色底），**绝不空白**。
 *   @param fallback 占位用的文字（人格名 / 用户称呼）
 */
@Composable
fun AvatarImage(
    path: String?,
    fallback: String?,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    val sizePx = with(LocalDensity.current) { size.roundToPx() }.coerceAtLeast(1)
    val bmp = rememberAvatarBitmap(path, sizePx)
    Box(
        modifier.size(size).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        if (bmp != null) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            Text(
                avatarInitial(fallback),
                fontSize = (size.value * 0.42f).sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * ★ 当前人格的头像路径（**每次重组都重读** —— 靠 [ChatUiState.revision] 触发；
 *   人格头像改了 ⇒ 调用方 bump ⇒ 这里拿到新路径 ⇒ 头像立刻换 ✓ 判据⑨）
 */
@Composable
fun rememberActivePersonaAvatar(): Pair<String?, String> {
    ChatUiState.revision   // ★ 读一下失效触发器（改头像后立刻生效）
    val ctx = LocalContext.current
    val p = remember(ChatUiState.revision) { runCatching { PersonaStore.active() }.getOrNull() }
    val path = remember(ChatUiState.revision, p?.id, p?.avatar) {
        p?.let { PersonaStore.avatarPathOf(it) }.orEmpty().takeIf { it.isNotBlank() }
    }
    return path to (p?.name ?: "AI")
}

/** ★ 用户档案头像路径（r210；同样吃 revision，档案头像改了也立刻生效） */
@Composable
fun rememberUserAvatar(): Pair<String?, String> {
    ChatUiState.revision
    val p = remember(ChatUiState.revision) { runCatching { UserProfileStore.get() }.getOrNull() }
    val path = p?.avatarPath?.takeIf { it.isNotBlank() && File(it).isFile }
    return path to (p?.call?.ifBlank { p?.name }.orEmpty().ifBlank { "我" })
}

/** 头像尺寸（列表里用 30dp —— 够看，不抢正文） */
val AVATAR_SIZE: Dp = 30.dp
