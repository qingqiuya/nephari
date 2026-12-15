package top.nephari.data

/**
 * ★★ 媒体 provider（图 / 视频）— 2026-12-05
 *
 * 口径（管理面参考通用做法，**存储自研**）：
 *   · **不另开一套 provider**：媒体 provider 就是「模型池里的一条连接」。
 *     某个模型被标成「能出图 / 能出视频」（CapabilityStore 的 IMAGE_OUT / VIDEO_OUT）⇒ 这条连接进媒体页。
 *   · 好处：key 只存一处（保险柜按连接 id 存）、编辑 / 代理 / 自定义头 / 停用全部复用；
 *     ✗ 不再造第二个「媒体连接」概念 —— 那会出现两把 key 不一致的坑。
 *   · 能力是**每模型一格**（MANUAL 锁死；自动/声明都能被人工盖过）—— 与其它能力位同一套，
 *     所以媒体页只做「看 / 标 / 用」，不新造写入通道。
 *
 * 「媒体 provider」的判据：**至少一个模型**某种媒体能力 `value == true`。
 *   · 没有结论（null）不算 —— 否则池子里每条连接都会跑到媒体页来，等于没筛选；
 *   · 详情页里可以给单个模型标「能 / 不能 / 清除」，标完立刻反映到这里。
 */
enum class MediaKind(val cap: Capability, val label: String, val mark: String, val role: SlotRole) {
    IMAGE(Capability.IMAGE_OUT, "图片", "🖼", SlotRole.IMAGE),
    VIDEO(Capability.VIDEO_OUT, "视频", "🎬", SlotRole.VIDEO);

    companion object {
        /** 岗位 → 媒体类型（媒体页两行岗位卡用；反查不到 ⇒ null） */
        fun ofRole(role: SlotRole): MediaKind? = entries.firstOrNull { it.role == role }
    }
}

/** 视频扩展名（聊天里 `![说明](…mp4)` 走 VideoBlock）；图片那堆仍在 ChatImage 里判 */
private val VIDEO_EXTS = listOf(".mp4", ".mov", ".webm", ".mkv", ".m4v", ".avi")
private val IMAGE_EXTS = listOf(".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp", ".heic", ".heif", ".avif", ".svg")

/**
 * 按路径/URL 的扩展名判「这条 markdown 媒体该画成图还是视频」。
 * @return null = 认不出（交给原有分支：图片块兜底）
 */
fun mediaKindOfPath(spec: String): MediaKind? {
    val bare = spec.lowercase().substringBefore('?').substringBefore('#')
    if (VIDEO_EXTS.any { bare.endsWith(it) }) return MediaKind.VIDEO
    if (IMAGE_EXTS.any { bare.endsWith(it) }) return MediaKind.IMAGE
    return null
}

/** 默认能力读取口（读 CapabilityStore；单测可传自己的 lambda，不碰 Android） */
fun defaultMediaCap(conn: Connection): (ModelEntry, MediaKind) -> CapValue? =
    { m, k -> CapabilityStore.get(conn.provider, conn.baseUrl, m.modelId, k.cap) }

/** 这条连接上已确认能做的媒体种类（空白集合 = 还没标记） */
fun mediaKindsOf(
    conn: Connection,
    capOf: (ModelEntry, MediaKind) -> CapValue? = defaultMediaCap(conn),
): Set<MediaKind> = MediaKind.entries
    .filter { k -> conn.models.any { capOf(it, k)?.value == true } }
    .toSet()

/** 这条连接上某媒体类型有几个模型被确认能做（= 已标记 true 的个数） */
fun mediaModelCount(
    conn: Connection,
    kind: MediaKind,
    capOf: (ModelEntry, MediaKind) -> CapValue? = defaultMediaCap(conn),
): Int = conn.models.count { capOf(it, kind)?.value == true }

/**
 * 媒体 provider 清单（池子过滤）。
 * ★ 只看**启用**的连接 / 启用的模型 —— 停用的东西出现在管理页会让人以为还能用。
 */
fun mediaProviders(
    conns: List<Connection>,
    capOf: (Connection) -> (ModelEntry, MediaKind) -> CapValue? = ::defaultMediaCap,
): List<Connection> = conns.filter { c ->
    if (!c.enabled) return@filter false
    val enabledOnly = c.copy(models = c.models.filter { it.enabled })
    mediaKindsOf(enabledOnly, capOf(c)).isNotEmpty()
}

/** 一行摘要（列表行右侧那串）：`🖼2 · 🎬1`；一个都没标 ⇒ `未标记` */
fun mediaSummary(
    conn: Connection,
    capOf: (ModelEntry, MediaKind) -> CapValue? = defaultMediaCap(conn),
): String {
    val parts = MediaKind.entries.mapNotNull { k ->
        val n = mediaModelCount(conn, k, capOf)
        if (n > 0) "${k.mark}$n" else null
    }
    return if (parts.isEmpty()) "未标记" else parts.joinToString(" · ")
}

/**
 * 按模型名**猜**媒体类型 —— 只做**提示**（详情页显示「看名字像图片模型」），
 *   ★ 不写进能力位：猜错会锁死一格（MANUAL），比不猜更糟。
 * ★ 先判视频：`grok-imagine-video` 同时含 imagine/image 类词，视频优先才不会判错。
 */
fun guessMediaKind(modelId: String): MediaKind? {
    val m = modelId.lowercase()
    if (VIDEO_WORDS.any { m.contains(it) }) return MediaKind.VIDEO
    if (IMAGE_WORDS.any { m.contains(it) }) return MediaKind.IMAGE
    return null
}

private val VIDEO_WORDS = listOf(
    "video", "veo", "kling", "seedance", "cogvideo", "hailuo", "pika",
    "runway", "luma", "t2v", "i2v", "text-to-video", "image-to-video",
)

private val IMAGE_WORDS = listOf(
    "image", "imagen", "dall-e", "dalle", "gpt-image", "flux", "seedream",
    "stable-diffusion", "midjourney", "kolors", "recraft", "ideogram", "dreamina",
    "t2i", "text-to-image",
)
