package top.nephari.exec

/**
 * ★★ r318（2026-10-17）：**受限 root 的宿主侧闸门** —— 不让人（模型）把手机写成砖。
 *
 * 背景（作者口径）：root 分两层 ——
 *   · **受限 root（默认，模型用）**：沙盒里有真 root、有网、能装包；手机上也能用 root，
 *     但**分区/裸盘/刷机这类"一碰就砖"的路必须挡住**；
 *   · **不受限 root（显式开）**：真不设防（见 `Prefs.sandboxTrueRoot`）。
 *
 * ★ 这只是**宿主面**的闸（`host.exec` 那种整机 root 口）。
 *   沙盒内那层靠 helper 的 `--bounding-set`（sys_admin/mknod/sys_ptrace 等 6 项）——
 *   两道正好互补：沙盒里 mknod 被拒，宿主面 dd 裸分区被拒。
 *
 * ★ 明说边界：这是**模式匹配**，不是内核级沙箱 —— 拦的是"常见砖法"，
 *   真要绕过总有办法（所以它是"防手滑"，不是"防恶意"）。要真放开就去开不受限档。
 */
object RootGuard {

    private data class Rule(val re: Regex, val why: String)

    private val RULES = listOf(
        Rule(Regex("""/dev/block\b"""), "碰 /dev/block（分区设备）"),
        Rule(Regex("""/dev/mtd\b"""), "碰 /dev/mtd（裸 flash）"),
        Rule(Regex("""by-name"""), "按分区名找设备（by-name）"),
        Rule(Regex("""\bmknod\b"""), "造设备节点（能造出裸分区入口）"),
        Rule(Regex("""\bmkfs(\.[a-z0-9]+)?\b"""), "格式化分区"),
        Rule(Regex("""\bwipefs\b|\bblockdev\b"""), "擦分区/改块设备参数"),
        Rule(Regex("""\b(sgdisk|gdisk|fdisk|parted)\b"""), "改分区表"),
        Rule(Regex("""\bflash\b|\bfastboot\b"""), "刷机"),
        Rule(Regex("""\breboot\s+(bootloader|recovery|edl|sideload)\b"""), "重启进刷机模式"),
        Rule(Regex("""\bmount\b[^\n]*/dev/"""), "把分区设备挂进来"),
        Rule(Regex("""\bdd\b[^\n]*\bof=/dev/"""), "dd 直接写设备"),
        Rule(Regex("""(>|>>)\s*/dev/(block|mtd)"""), "重定向写设备节点"),
        Rule(Regex("""\brm\s+-[a-zA-Z]*r[a-zA-Z]*\s+/(system|vendor|boot|persist|metadata|dev)\b"""),
            "整目录删系统/引导分区"),
    )

    /**
     * @return null = 放行；非空 = 拒绝理由（**给人话，并告诉他怎么真干**）
     */
    fun check(cmd: String): String? {
        val c = cmd.trim()
        if (c.isEmpty()) return null
        // ★ 不受限档 ⇒ 不拦（他自己开的）
        // ⚠️ 单测里 Prefs 没初始化 ⇒ 按"受限"处理（失败朝安全那侧倒）
        val unrestricted = runCatching { top.nephari.Prefs.sandboxTrueRoot }.getOrDefault(false)
        if (unrestricted) return null
        for (r in RULES) {
            val m = r.re.find(c) ?: continue
            return "【受限 root 拦下】这条命令会${r.why}（命中「${m.value.take(24)}」）——\n" +
                "手机可能变砖/分区被改，**这一条没执行**。\n" +
                "· 只是误判？换个写法（别直接碰分区设备）\n" +
                "· 确实要这么干：设置 → 权限 → 打开「不受限 root」，再执行（后果自负）\n" +
                "· 沙盒里折腾不受影响：沙盒有真 root、有网，随便装随便跑"
        }
        return null
    }
}
