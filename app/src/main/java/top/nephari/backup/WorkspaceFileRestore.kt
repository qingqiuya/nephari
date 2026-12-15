package top.nephari.backup

import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.zip.ZipInputStream

/** Native workspace payload only. Never uses an archive path as a destination. */
internal object WorkspaceFileRestore {
    const val MAX_FILE = 16 * 1024 * 1024
    const val MAX_TOTAL = 128 * 1024 * 1024
    private const val MAX_COUNT = 10000
    data class Item(val workspace: Long, val relative: String, val content: ByteArray)
    data class Target(val id: Long, val root: String)
    data class Result(val restored: Int, val unchanged: Int, val failed: Int, val issues: List<String> = emptyList()) {
        val complete get() = failed == 0
        val summary get() = "工作区文件：恢复 $restored，同内容 $unchanged，未恢复/冲突 $failed（不覆盖现有文件）" +
            if (issues.isEmpty()) "" else "：${issues.joinToString("；")}"
    }

    fun validRelative(rel: String): Boolean = rel.isNotEmpty() && rel.length <= 4096 &&
        !rel.contains('\\') && !rel.contains(':') && !rel.any { it.code < 32 } &&
        rel.split('/').let { parts -> parts.size <= 128 && parts.all { it.isNotEmpty() && it != "." && it != ".." } }

    /** Only the standard app-owned ws/<id> layout is portable. rootfs/work and external roots are not. */
    fun portableRoot(root: String, id: Long): Boolean = id > 0 &&
        Regex("^/data/(?:user/[0-9]+|data)/top\\.nephari/files/ws/$id$").matches(root)

    fun fullRoot(filesDir: File, oldRoot: String, id: Long): String =
        if (portableRoot(oldRoot, id)) File(filesDir, "ws/$id").absolutePath else oldRoot

    /** Validate the complete manifest/payload before touching workspace data; bound actual inflated bytes. */
    fun read(bytes: ByteArray, requested: Boolean): List<Item>? {
        var total = 0L
        val payload = linkedMapOf<String, ByteArray>()
        var index: ByteArray? = null
        val seen = hashSetOf<String>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            var entries = 0
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++entries <= 50000) { "备份条目过多" }
                val name = entry.name
                val workspace = name.startsWith("files/")
                require(seen.add(name)) { "备份存在重复条目" }
                if (workspace) require(!entry.isDirectory) { "工作区文件条目不能是目录" }
                val output = if (workspace) ByteArrayOutputStream() else null
                val limit = if (name == "files/index.json") 1024 * 1024 else MAX_FILE
                var size = 0L
                val buffer = ByteArray(8192)
                while (true) {
                    val n = zip.read(buffer)
                    if (n < 0) break
                    size += n; total += n
                    require(total <= MAX_TOTAL && (!workspace || size <= limit)) { "备份解压大小超限" }
                    output?.write(buffer, 0, n)
                }
                if (workspace) {
                    require(payload.size < MAX_COUNT + 1) { "工作区文件过多" }
                    if (name == "files/index.json") index = output!!.toByteArray()
                    else payload[name] = output!!.toByteArray()
                }
            }
        }
        if (index == null && payload.isEmpty() && !requested) return null
        require(index != null) { "工作区文件清单缺失，未恢复文件" }
        val list = JSONArray(String(index!!, Charsets.UTF_8))
        require(list.length() <= MAX_COUNT) { "工作区文件过多" }
        val keys = hashSetOf<String>()
        val items = (0 until list.length()).map { i ->
            val o = list.getJSONObject(i)
            val id = o.getLong("ws")
            val rel = o.getString("rel")
            require(id > 0 && validRelative(rel)) { "工作区文件路径非法" }
            val key = "files/$id/$rel"
            require(keys.add(key)) { "工作区清单重复路径" }
            val content = payload[key] ?: error("工作区清单所列文件缺失")
            require(o.getLong("bytes") == content.size.toLong()) { "工作区文件长度不符" }
            Item(id, rel, content)
        }
        require(keys == payload.keys) { "存在未列入清单的工作区文件" }
        // Reject file/directory collisions before any writes, independent of archive order.
        keys.forEach { key ->
            var parent = key.substringBeforeLast('/')
            while (parent.startsWith("files/")) {
                require(parent !in keys) { "工作区清单文件/目录冲突" }
                parent = parent.substringBeforeLast('/', "")
            }
        }
        return items
    }

    private fun requireNoMountInside(base: java.nio.file.Path, parts: List<String>) {
        // Do not enter user bind mounts even if their textual root looks app-owned.
        val mounts = File("/proc/self/mountinfo").readLines().map { line ->
            val encoded = line.split(' ').getOrNull(4) ?: error("无法确认挂载边界")
            encoded.replace("\\040", " ").replace("\\011", "\t").replace("\\012", "\n").replace("\\134", "\\")
        }.toSet()
        var path = base
        for (part in parts) {
            path = path.resolve(part)
            require(path.toString() !in mounts) { "挂载目标不自动写入" }
        }
    }

    /** Map is FULL old->same id or MERGE old->new id. Missing/unsafe roots are explicit failures. */
    fun restore(filesDir: File, items: List<Item>, targets: Map<Long, Target>): Result {
        val base = filesDir.canonicalFile.toPath()
        var restored = 0; var unchanged = 0; var failed = 0
        val issues = mutableListOf<String>()
        items.forEach { item ->
            try {
                require(validRelative(item.relative) && item.workspace > 0 && item.content.size <= MAX_FILE)
                val target = targets[item.workspace] ?: error("工作区映射缺失")
                require(target.id > 0)
                val expected = File(filesDir, "ws/${target.id}").absolutePath
                require(target.root == expected) { "外部或特殊工作区不自动写入" }
                val parts = listOf("ws", target.id.toString()) + item.relative.split('/')
                requireNoMountInside(base, parts)
                // All untrusted descendants are opened relative to directory descriptors with
                // NOFOLLOW_LINKS. A path check followed by File.writeBytes would have a symlink race.
                val opened = mutableListOf<java.nio.file.DirectoryStream<java.nio.file.Path>>()
                try {
                    val first = Files.newDirectoryStream(base)
                    opened += first
                    var parent = first as? java.nio.file.SecureDirectoryStream<java.nio.file.Path>
                        ?: error("文件系统不支持安全目录操作，未写入")
                    val baseStream = parent
                    for (part in parts.dropLast(1)) {
                        val name = base.fileSystem.getPath(part)
                        val child = try {
                            parent.newDirectoryStream(name, NOFOLLOW_LINKS)
                        } catch (_: java.nio.file.NoSuchFileException) {
                            // SecureDirectoryStream has no mkdirat. Create a fresh empty directory
                            // in the trusted app base, then descriptor-relative rename it into place.
                            val staged = Files.createTempDirectory(base, ".restore-dir-")
                            try {
                                baseStream.move(staged.fileName, parent, name)
                            } finally {
                                // Only our empty staging directory; never recurse/delete user content.
                                try { baseStream.deleteDirectory(staged.fileName) }
                                catch (_: java.nio.file.NoSuchFileException) { }
                            }
                            parent.newDirectoryStream(name, NOFOLLOW_LINKS)
                        }
                        opened += child
                        parent = child
                    }
                    val name = base.fileSystem.getPath(parts.last())
                    val attrs = try {
                        parent.getFileAttributeView(name, java.nio.file.attribute.BasicFileAttributeView::class.java, NOFOLLOW_LINKS).readAttributes()
                    } catch (_: java.nio.file.NoSuchFileException) { null }
                    if (attrs != null) {
                        require(attrs.isRegularFile && attrs.size() == item.content.size.toLong()) { "文件冲突" }
                        val current = parent.newByteChannel(name, setOf(java.nio.file.StandardOpenOption.READ, NOFOLLOW_LINKS)).use { channel ->
                            val buffer = java.nio.ByteBuffer.allocate(item.content.size + 1)
                            while (buffer.hasRemaining() && channel.read(buffer) >= 0) { }
                            buffer.flip()
                            ByteArray(buffer.remaining()).also { buffer.get(it) }
                        }
                        require(current.contentEquals(item.content)) { "文件冲突" }
                        unchanged++
                    } else {
                        // CREATE_NEW is exclusive, including a racing symlink/file. Never replace.
                        // A failed write can leave a partial NEW file; report failure, do not delete it.
                        parent.newByteChannel(name, setOf(java.nio.file.StandardOpenOption.WRITE,
                            java.nio.file.StandardOpenOption.CREATE_NEW, NOFOLLOW_LINKS)).use { channel ->
                            val buffer = java.nio.ByteBuffer.wrap(item.content)
                            while (buffer.hasRemaining()) channel.write(buffer)
                            (channel as? java.nio.channels.FileChannel)?.force(true)
                        }
                        restored++
                    }
                } finally { opened.asReversed().forEach { it.close() } }
            } catch (e: Exception) {
                failed++
                if (issues.size < 3) issues += "工作区 ${item.workspace}/${item.relative.take(80)}：${e.message?.take(120) ?: e.javaClass.simpleName}"
            }
        }
        return Result(restored, unchanged, failed, issues)
    }
}
