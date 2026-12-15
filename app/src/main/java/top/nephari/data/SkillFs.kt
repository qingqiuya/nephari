package top.nephari.data

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipInputStream

/**
 * ★★ r293（P1 · 技能目录版）：**技能的落盘层** —— 技能 = 一个目录 ＋ `SKILL.md`。
 *
 * 口径：
 *   · 根目录 = `<filesDir>/skills/`；一个技能 = 一个子目录，里面必须有 `SKILL.md`
 *   · `SKILL.md` = **frontmatter**（`name` / `description`；正文 = 指令）
 *   · ★ 目录名（`dir_name`）= 内部稳定 id；`name` = frontmatter 里的名字（可改）
 *   · ★ 一切路径 resolve 必须 `resolveInside`（✗ 不许 `..` 逃逸）—— 与 r292 的 `PathSafety` 同口径
 *   · 落盘走**原子写**（staging + rename），失败不动旧目录
 */
object SkillFs {

    const val SKILL_MD = "SKILL.md"

    fun root(ctx: Context): File = File(ctx.filesDir, "skills").apply { if (!exists()) mkdirs() }

    /** 目录名净化：只留字母/数字/中日韩/`-`/`_`；空白转 `-`；空 ⇒ 兜底 */
    fun sanitize(s: String): String {
        val t = s.trim().replace(Regex("\\s+"), "-")
            .map { c -> if (c.isLetterOrDigit() || c == '-' || c == '_') c else '-' }
            .joinToString("")
            .trim('-')
        return t.take(48).ifBlank { "skill" }
    }

    /** 给一个技能生成**不与现有目录冲突**的目录名 */
    fun uniqueDirName(ctx: Context, base: String, selfDir: String? = null): String {
        val root = root(ctx)
        val b = sanitize(base)
        if (selfDir == b) return b
        var cand = b
        var i = 2
        while (File(root, cand).exists() && cand != selfDir) { cand = "$b-$i"; i++ }
        return cand
    }

    fun dirOf(ctx: Context, dirName: String): File? {
        if (dirName.isBlank()) return null
        if (dirName == "." || dirName == "..") return null
        if (dirName.contains('/') || dirName.contains('\\')) return null
        val root = root(ctx).canonicalFile
        val d = File(root, dirName).canonicalFile
        return d.takeIf { it.parentFile == root }
    }

    /** ★ 路径穿越防护：相对路径只能在技能目录内（`resolveSkillFile`） */
    fun resolveInside(skillDir: File, relative: String): File? {
        if (relative.isBlank()) return null
        val canonicalDir = skillDir.canonicalFile
        val target = File(canonicalDir, relative).canonicalFile
        val dp = canonicalDir.path
        return target.takeIf { it.path == dp || it.path.startsWith(dp + File.separator) }
    }

    // ---------------- SKILL.md 读写（frontmatter 解析，免 yaml 库） ----------------

    data class Md(val name: String, val description: String, val body: String)

    /** 解析：`---\nname: …\ndescription: …\n---\n正文` */
    fun parse(content: String): Md? {
        if (!content.startsWith("---")) return null
        val nl = content.indexOf('\n')
        if (nl < 0) return null
        val rest = content.substring(nl + 1)
        val endM = Regex("(^|\n)---[ \t]*(\r?\n|$)").find(rest) ?: return null
        val fm = rest.substring(0, endM.range.first)
        val body = rest.substring(endM.range.last + 1).trimStart('\r', '\n')
        var name = ""; var desc = ""
        val lines = fm.split('\n')
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val m = Regex("^([A-Za-z_][A-Za-z0-9_-]*)\\s*:\\s*(.*)$").find(line.trimEnd())
            if (m == null) { i++; continue }
            val key = m.groupValues[1].lowercase()
            var v = m.groupValues[2].trim()
            // 块标量 `>` / `|`（把后续缩进行并进来）
            if (v == ">" || v == "|" || v == ">-" || v == "|-") {
                val sb = StringBuilder(); val fold = v.startsWith(">")
                var j = i + 1
                while (j < lines.size && (lines[j].startsWith(" ") || lines[j].startsWith("\t") || lines[j].isBlank())) {
                    if (lines[j].isNotBlank()) { if (sb.isNotEmpty()) sb.append(if (fold) ' ' else '\n'); sb.append(lines[j].trim()) }
                    j++
                }
                v = sb.toString(); i = j - 1
            }
            v = v.trim().removeSurrounding("\"").removeSurrounding("'")
            when (key) { "name" -> name = v; "description" -> desc = v }
            i++
        }
        return Md(name, desc, body)
    }

    fun compose(name: String, description: String, body: String): String =
        "---\n" + "name: " + yamlScalar(name) + "\n" + "description: " + yamlScalar(description) + "\n---\n\n" + body.trimEnd() + "\n"

    private fun yamlScalar(s: String): String =
        if (s.contains('\n')) "|-\n" + s.trimEnd().lines().joinToString("\n") { "  " + it }
        else "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    fun readMd(skillDir: File): Md? {
        val f = File(skillDir, SKILL_MD)
        if (!f.exists()) return null
        return runCatching { parse(f.readText()) }.getOrNull()
    }

    fun rawBody(skillDir: File): String? = readMd(skillDir)?.body

    /** 写一个技能目录（原子：staging → rename）。files 的键 = 相对路径。 */
    fun writeSkill(ctx: Context, dirName: String, files: Map<String, ByteArray>): Boolean {
        val root = root(ctx)
        val target = dirOf(ctx, dirName) ?: return false
        val staging = File(root, ".$dirName.staging." + System.nanoTime())
        var backup: File? = null
        return try {
            if (!staging.mkdirs()) return false
            for ((rel, bytes) in files) {
                val t = resolveInside(staging, rel) ?: return false
                t.parentFile?.mkdirs(); t.writeBytes(bytes)
            }
            if (!File(staging, SKILL_MD).exists()) return false
            if (target.exists()) {
                backup = File(root, ".$dirName.backup." + System.nanoTime())
                if (!target.renameTo(backup)) return false
            }
            if (!staging.renameTo(target)) {
                backup?.renameTo(target); return false
            }
            backup?.deleteRecursively()
            true
        } catch (e: Exception) {
            if (backup != null && !target.exists()) backup.renameTo(target)
            false
        } finally {
            if (staging.exists()) staging.deleteRecursively()
            if (backup?.exists() == true && target.exists()) backup.deleteRecursively()
        }
    }

    /** 编辑只替换正文文件；数据库拒绝保存时恢复旧正文，附件从不参与替换。 */
    fun updateMd(ctx: Context, dirName: String, text: String, persist: () -> Boolean): Boolean {
        val dir = dirOf(ctx, dirName) ?: return false
        // 不允许通过技能目录的符号链接写到另一个技能。
        if (dir != File(root(ctx).canonicalFile, dirName).absoluteFile) return false
        return updateMdFile(dir, text, persist)
    }

    @Synchronized
    internal fun updateMdFile(dir: File, text: String, persist: () -> Boolean): Boolean {
        var staging: File? = null
        var backup: File? = null
        var replaced = false
        var keepBackup = false
        return try {
            if (java.nio.file.Files.isSymbolicLink(dir.toPath())) return false
            if (!dir.isDirectory && !dir.mkdirs()) return false
            val target = File(dir, SKILL_MD)
            if (target.canonicalFile != target.absoluteFile || (target.exists() && !target.isFile)) return false
            staging = File.createTempFile(".SKILL-", ".tmp", dir)
            java.io.FileOutputStream(staging).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8)); out.fd.sync()
            }
            if (target.exists()) {
                backup = File.createTempFile(".SKILL-", ".backup", dir)
                target.copyTo(backup, overwrite = true)
            }
            java.nio.file.Files.move(staging.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            replaced = true
            if (!persist()) throw java.io.IOException("Skill index rejected save")
            true
        } catch (e: Exception) {
            if (replaced) {
                try {
                    val target = File(dir, SKILL_MD)
                    if (backup != null) {
                        java.nio.file.Files.move(backup.toPath(), target.toPath(),
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    } else java.nio.file.Files.delete(target.toPath())
                } catch (rollback: Exception) {
                    keepBackup = true // 保留恢复材料，不能在 finally 里销毁。
                    throw java.io.IOException("Skill save rollback failed; backup retained at $backup", rollback)
                }
            }
            false
        } finally {
            staging?.delete()
            if (!keepBackup) backup?.delete()
        }
    }

    fun deleteSkillDir(ctx: Context, dirName: String): Boolean {
        val d = dirOf(ctx, dirName) ?: return false
        return d.deleteRecursively()
    }

    /** 磁盘上所有含 SKILL.md 的技能目录名 */
    fun skillDirs(ctx: Context): List<String> =
        root(ctx).listFiles()?.filter { it.isDirectory && File(it, SKILL_MD).exists() }?.map { it.name }?.sorted() ?: emptyList()

    // ---------------- 导入（zip / 链接） ----------------

    sealed class ImportResult {
        data class Ok(val names: List<String>) : ImportResult()
        /** ★ 部分成功：导进去几个，另有几个因为格式不合规被**如实跳过**（不假装全成功，也不整批失败） */
        data class Partial(val names: List<String>, val skipped: List<String>) : ImportResult()
        data class Fail(val reason: String) : ImportResult()
    }

    /** 一次导入的上限：防大仓库/zip 炸弹把手机拖死（也要如实报，✗ 不静默截断） */
    private const val MAX_FILES = 1200
    private const val MAX_BYTES = 12L * 1024 * 1024

    /**
     * ★★ 2026-11-27（beta 0.5.0）：**从「路径 → 内容」的文件表认技能**（zip 与 GitHub 共用这一套）。
     *
     * 认法（`planSkills`）：
     *   · 凡是 `<…>/SKILL.md` 的父目录 = 一个技能目录
     *   · **只留最外层**：内层目录里的 SKILL.md 属于外层技能的文件，不另立一个技能
     *     （修掉旧实现的真 bug：旧代码只挑「第一个 SKILL.md」，然后把**整个仓库**的文件
     *      按原相对路径塞进同一个技能目录 ⇒ 目录树乱七八糟、还拖下来一堆不相干文件）
     *   · 每个技能必须 `name` + `description`，缺一个就**跳过并报原因**（✗ 不半吞）；全废才算失败
     */
    fun importFromFiles(ctx: Context, files: Map<String, ByteArray>): ImportResult {
        if (files.isEmpty()) return ImportResult.Fail("包里没有文件")
        if (files.size > MAX_FILES) return ImportResult.Fail("文件太多（${files.size} 个 > $MAX_FILES）—— 请给到具体技能目录")
        val total = files.values.sumOf { it.size.toLong() }
        if (total > MAX_BYTES) return ImportResult.Fail("内容太大（${total / 1024 / 1024}MB > 12MB）—— 请给到具体技能目录")

        val plans = planSkills(files.keys)
        if (plans.isEmpty()) {
            return ImportResult.Fail("包里没有 SKILL.md（技能必须是一个目录 ＋ 目录里有 SKILL.md）")
        }
        val names = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        for (plan in plans) {
            val mdText = files[plan.mdPath]?.toString(Charsets.UTF_8)
            if (mdText == null) { skipped += "${plan.mdPath}：读不出来"; continue }
            val parsed = parse(mdText)
            if (parsed == null) { skipped += "${plan.mdPath}：开头必须是 frontmatter（--- … ---）"; continue }
            if (parsed.name.isBlank()) { skipped += "${plan.mdPath}：缺 name"; continue }
            if (parsed.description.isBlank()) { skipped += "${plan.mdPath}：缺 description"; continue }
            // 只收本技能目录下的文件（✗ 不收嵌套的其它技能，也不收目录外的）
            val out = LinkedHashMap<String, ByteArray>()
            for ((path, content) in files) {
                val rel = relativeTo(path, plan.base) ?: continue
                out[if (rel.equals(SKILL_MD, true)) SKILL_MD else rel] = content
            }
            if (out[SKILL_MD] == null) out[SKILL_MD] = mdText.toByteArray()
            // ★ 同名技能已存在 ⇒ **就地更新**（再导一次 = 升级，不建 `名字-2`）；只有真不同名才新建目录
            val sameName = SkillRepo.list().firstOrNull { it.name == parsed.name && it.dirName.isNotBlank() }
            val dirName = sameName?.dirName ?: uniqueDirName(ctx, parsed.name)
            if (!writeSkill(ctx, dirName, out)) { skipped += "${parsed.name}：保存失败"; continue }
            names += parsed.name
            SkillRepo.upsertFromDisk(ctx, dirName)
        }
        val uniq = names.distinct()
        return when {
            uniq.isEmpty() -> ImportResult.Fail(skipped.joinToString("；").ifBlank { "没有可导入的技能" })
            skipped.isEmpty() -> ImportResult.Ok(uniq)
            else -> ImportResult.Partial(uniq, skipped)
        }
    }

    /** 一个技能目录在文件表里的位置（`base` 是目录前缀，可能是空串 = 根目录） */
    data class SkillPlan(val base: String, val mdPath: String)

    /** ★ 纯函数（单测覆盖）：从文件路径表里认出「该导入哪几个技能」，只留最外层 */
    fun planSkills(paths: Collection<String>): List<SkillPlan> {
        val mds = paths.filter { it.substringAfterLast('/').equals(SKILL_MD, true) }
        if (mds.isEmpty()) return emptyList()
        val bases = mds.map { it.substringBeforeLast('/', "") }.distinct()
        val outer = bases.filter { b -> bases.none { o -> o != b && inside(b, o) } }.sorted()
        return outer.mapNotNull { b ->
            val md = mds.firstOrNull { it.substringBeforeLast('/', "") == b } ?: return@mapNotNull null
            SkillPlan(b, md)
        }
    }

    /** zip 导入：解开 ⇒ 同一条认技能的路 */
    fun importZip(ctx: Context, bytes: ByteArray): ImportResult {
        val files = LinkedHashMap<String, ByteArray>()   // 归一化相对路径 → 内容
        try {
            ZipInputStream(bytes.inputStream()).use { zin ->
                while (true) {
                    val e = zin.nextEntry ?: break
                    try {
                        if (!e.isDirectory) {
                            val p = normalizeZipPath(e.name)
                            if (p != null) files[p] = zin.readBytes()
                        }
                    } finally { zin.closeEntry() }
                    if (files.size > MAX_FILES * 4) return ImportResult.Fail("压缩包条目太多（>${MAX_FILES * 4}）—— 不像技能包")
                }
            }
        } catch (ex: Exception) {
            return ImportResult.Fail("打不开这个 zip（不是 zip / 已损坏）：${ex.javaClass.simpleName}")
        }
        if (files.isEmpty()) return ImportResult.Fail("zip 里没有文件")
        return importFromFiles(ctx, files)
    }

    /** 单个 SKILL.md（链接直接给的 .md 文本） */
    fun importSkillMdText(ctx: Context, text: String): ImportResult {
        val parsed = parse(text) ?: return ImportResult.Fail("SKILL.md 格式不对：开头必须是 frontmatter（--- … ---）")
        if (parsed.name.isBlank()) return ImportResult.Fail("缺 `name` 字段")
        if (parsed.description.isBlank()) return ImportResult.Fail("缺 `description` 字段")
        val dirName = uniqueDirName(ctx, parsed.name)
        if (!writeSkill(ctx, dirName, mapOf(SKILL_MD to text.toByteArray()))) return ImportResult.Fail("保存失败")
        SkillRepo.upsertFromDisk(ctx, dirName)
        return ImportResult.Ok(listOf(parsed.name))
    }

    /**
     * ★★ 2026-11-27：**GitHub 仓库 zip 直链导入**（首选路）。
     *
     * 为什么不走 Contents API 当主路：
     *   · API 未登录只有 **60 次/小时** 的配额，而递归列目录是一个目录一次请求 ⇒ 一两个技能就见底；
     *   · 实测真机第一次拉 `anthropics/skills/.../doc-coauthoring` 就整条失败（返回码拿不到，只剩一句失败）。
     * 所以改成**一次下载仓库 zip**（`codeload.github.com`，不吃 API 配额、也不走 api 域名），再在本地按
     * `<repo>-<branch>/<path>` 剥掉顶层目录、只收目标子树。API 那条留作兜底。
     */
    fun importGithubZip(ctx: Context, owner: String, repo: String, branch: String, path: String): ImportResult {
        val sub = path.trim('/')
        val branches = if (branch.isBlank() || branch == "HEAD") listOf("main", "master") else listOf(branch)
        var lastErr = ""
        for (br in branches) {
            val url = "https://codeload.github.com/$owner/$repo/zip/refs/heads/$br"
            val bytes = httpGetBytes(url) ?: run { lastErr = "下载仓库 zip 失败（$br）"; continue }
            if (bytes.size > MAX_BYTES * 4) return ImportResult.Fail("仓库太大（${bytes.size / 1024 / 1024}MB）—— 请给到具体技能目录")
            val files = LinkedHashMap<String, ByteArray>()
            try {
                ZipInputStream(bytes.inputStream()).use { zin ->
                    while (true) {
                        val e = zin.nextEntry ?: break
                        try {
                            if (!e.isDirectory) {
                                // 剥掉 `repo-branch/` 这一层
                                val raw = normalizeZipPath(e.name) ?: continue
                                val inner = raw.substringAfter('/', "")
                                if (inner.isBlank()) continue
                                if (sub.isNotEmpty() && !inside(inner, sub)) continue
                                val rel = if (sub.isEmpty()) inner else inner.removePrefix("$sub/").takeIf { it != inner } ?: continue
                                files[rel] = zin.readBytes()
                            }
                        } finally { zin.closeEntry() }
                        if (files.size > MAX_FILES * 4) break
                    }
                }
            } catch (ex: Exception) {
                lastErr = "解不开仓库 zip：${ex.javaClass.simpleName}"
                continue
            }
            if (files.isEmpty()) { lastErr = "包在这个路径下没有文件（$sub）"; continue }
            return importFromFiles(ctx, files)
        }
        return ImportResult.Fail(lastErr.ifBlank { "下载 GitHub 仓库失败" })
    }

    /**
     * 从 GitHub 目录导入（Contents API 递归）。
     * ★ 2026-11-27 改：先**把目录树列全**（含所有 SKILL.md），再用 [planSkills] 认技能，
     *   然后**只下载入选技能目录里的文件** —— 旧实现把整棵子树都拉下来，既慢又污染技能目录。
     */
    fun importGithubDir(ctx: Context, owner: String, repo: String, branch: String, path: String): ImportResult {
        val base = path.trim('/')
        val collected = LinkedHashMap<String, String>()   // 仓库内**绝对**路径 → download_url
        if (!listContents(owner, repo, branch, base, collected)) {
            return ImportResult.Fail("读取 GitHub 目录失败（仓库/分支/路径不对，或 API 限流 60 次/小时）")
        }
        if (collected.size > MAX_FILES * 4) {
            return ImportResult.Fail("这个链接下文件太多（${collected.size} 个）—— 请给到具体技能目录，别给仓库根")
        }
        val plans = planSkills(collected.keys)
        if (plans.isEmpty()) return ImportResult.Fail("链接里没有 SKILL.md（技能必须是一个目录 ＋ 目录里有 SKILL.md）")

        val wanted = LinkedHashMap<String, String>()
        for (plan in plans) for ((p, u) in collected) if (relativeTo(p, plan.base) != null) wanted[p] = u
        var total = 0L
        val files = LinkedHashMap<String, ByteArray>()
        for ((p, u) in wanted) {
            val bytes = httpGetBytes(u) ?: return ImportResult.Fail("下载失败：$p（检查链接/网络）")
            total += bytes.size
            if (total > MAX_BYTES) return ImportResult.Fail("下载内容太大（>12MB）—— 请给到具体技能目录")
            files[p] = bytes
        }
        return importFromFiles(ctx, files)
    }

    private fun listContents(owner: String, repo: String, branch: String, dir: String, out: MutableMap<String, String>): Boolean {
        val url = "https://api.github.com/repos/$owner/$repo/contents/$dir?ref=$branch"
        val json = httpGet(url) ?: return false
        val arr = runCatching { org.json.JSONArray(json) }.getOrNull() ?: return false
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val type = o.optString("type"); val p = o.optString("path")
            when (type) {
                "file" -> {
                    val dl = o.optString("download_url").takeIf { it.isNotBlank() } ?: return false
                    out[p] = dl
                }
                "dir" -> if (!listContents(owner, repo, branch, p, out)) return false
            }
            if (out.size > MAX_FILES * 4) return true   // 够多了，别再往下爬
        }
        return true
    }

    private fun httpGetBytes(url: String): ByteArray? = runCatching {
        val c = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 10000; readTimeout = 30000
            setRequestProperty("User-Agent", "Nephari/0.8.55 (Android)")
        }
        try { if (c.responseCode == 200) c.inputStream.readBytes() else null } finally { c.disconnect() }
    }.getOrNull()

    private fun httpGet(url: String): String? = runCatching {
        val c = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 10000; readTimeout = 30000
            setRequestProperty("User-Agent", "Nephari/0.8.55 (Android)")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try { if (c.responseCode == 200) c.inputStream.bufferedReader().readText() else null } finally { c.disconnect() }
    }.getOrNull()

    private fun normalizeZipPath(path: String): String? {
        val parts = path.replace('\\', '/').trimStart('/').split('/').filter { it.isNotBlank() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." }) return null
        return parts.joinToString("/")
    }

    private fun inside(path: String, base: String) = base.isBlank() || path == base || path.startsWith("$base/")

    private fun relativeTo(path: String, base: String): String? {
        if (base.isBlank()) return path
        if (path == base) return null
        return path.removePrefix("$base/").takeIf { it != path }
    }

    /** 给「链接」导入判类型并派发 */
    fun importLink(ctx: Context, url: String): ImportResult {
        val u = url.trim()
        if (u.isBlank()) return ImportResult.Fail("链接是空的")
        // GitHub blob / raw（单个文件）：.md 当 SKILL.md，其它文件交给它所在目录
        Regex("^https?://github\\.com/([^/]+)/([^/]+)/(?:blob|raw)/([^/]+)/(.+)$").find(u)?.let { m ->
            val owner = m.groupValues[1]; val repo = m.groupValues[2]
            val branch = m.groupValues[3]; val path = m.groupValues[4]
            if (path.endsWith(".md", true)) {
                val raw = "https://raw.githubusercontent.com/$owner/$repo/$branch/$path"
                val text = httpGet(raw) ?: return ImportResult.Fail("下载失败（检查链接/网络）：$raw")
                return importSkillMdText(ctx, text)
            }
            return importGithubDir(ctx, owner, repo, branch, path.substringBeforeLast('/', ""))
        }
        // raw.githubusercontent.com/<o>/<r>/<branch>/<path>
        Regex("^https?://raw\\.githubusercontent\\.com/([^/]+)/([^/]+)/([^/]+)/(.+)$").find(u)?.let { m ->
            val text = httpGet(u) ?: return ImportResult.Fail("下载失败（检查链接/网络）：$u")
            return importSkillMdText(ctx, text)
        }
        // GitHub 仓库/目录
        Regex("^https?://github\\.com/([^/]+)/([^/]+)(?:/tree/([^/]+)(/.*)?)?/?$").find(u)?.let { m ->
            val owner = m.groupValues[1]; val repo = m.groupValues[2]
            val branch = m.groupValues[3].ifBlank { "HEAD" }
            val sub = m.groupValues[4].trimStart('/').removeSuffix(".git")
            // ★ 先试「仓库 zip 直链」（一次请求、不吃 API 配额）；失败才退 API 逐目录
            val zipTry = importGithubZip(ctx, owner, repo, branch, sub)
            if (zipTry !is ImportResult.Fail) return zipTry
            val apiTry = importGithubDir(ctx, owner, repo, branch, sub)
            return if (apiTry is ImportResult.Fail) {
                ImportResult.Fail("两条路都没成 ｜ zip：${zipTry.reason} ｜ API：${apiTry.reason}")
            } else apiTry
        }
        // 直接给一个 .md（SKILL.md）
        if (u.endsWith(".md", true) || u.endsWith(".markdown", true)) {
            val text = httpGet(u) ?: return ImportResult.Fail("下载失败（检查链接/网络）：$u")
            return importSkillMdText(ctx, text)
        }
        // zip 直链
        if (u.endsWith(".zip", true)) {
            val bytes = runCatching {
                (java.net.URL(u).openConnection() as java.net.HttpURLConnection).apply {
                    connectTimeout = 10000; readTimeout = 30000
                    setRequestProperty("User-Agent", "Nephari/0.8.55 (Android)")
                }.let { c -> try { c.inputStream.readBytes() } finally { c.disconnect() } }
            }.getOrNull() ?: return ImportResult.Fail("下载 zip 失败（检查链接/网络）：$u")
            return importZip(ctx, bytes)
        }
        return ImportResult.Fail("认不出的链接：只支持 GitHub 仓库/目录链接、SKILL.md 直链、或 .zip 直链")
    }

    /** 供 diagnostics：技能目录概览 */
    fun dump(ctx: Context): JSONObject = JSONObject().apply {
        put("root", root(ctx).absolutePath)
        put("dirs", org.json.JSONArray(skillDirs(ctx)))
    }
}
