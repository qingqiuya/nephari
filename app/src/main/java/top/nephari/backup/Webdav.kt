package top.nephari.backup

import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * ★★ beta 0.3.x：**WebDAV 备份出口**（2026-11-27）
 *
 * 定位：**本地快照是主，WebDAV 是副本**。备份照旧先在本机出 zip（`BackupManager.exportNative`），
 * 成功之后再把同一份字节 PUT 到远端；远端失败绝不影响本地那份。
 *
 * 为什么只做 WebDAV、不做 S3（作者已确认）：S3 要交 AccessKey 给第三方云；自家史瓦希就有 WebDAV，
 * 只在自家 NAS 上跑 MinIO 等于为同一个 NAS 维护两套接口。真需要外网/跨地再说。
 *
 * 实现口径（全部只用已有依赖 OkHttp + 正则，**不引新库**）：
 *  · 认证：HTTP Basic（绝大多数 NAS / Nextcloud 都认）；**不实现 Digest**（真遇上再说，如实报 401）
 *  · 列目录：`PROPFIND` + `Depth: 1`，自己解 XML（只要 href / 长度 / 修改时间 / 是否目录）
 *  · 建目录：`MKCOL`（已存在会回 405，按成功算）
 *  · 上传/下载：`PUT` / `GET`
 *  · 轮转：只删**我们自己起的名字**（`nephari-*.zip`），别人的文件一个都不碰
 *
 * ★ 安全：口令走 `SecretStore`（Android Keystore 加密），**不进备份包**、不落日志、不拼进异常信息。
 */
object Webdav {

    /** 一次配置。url 是**目录**（末尾斜杠可有可无），例如 `http://192.0.2.10:5005/nephari` */
    data class Cfg(val url: String, val user: String, val pass: String) {
        val base: String get() = normalize(url)
        fun fileUrl(name: String) = "${base}/${encodeName(name)}"
    }

    /** 远端一个条目 */
    data class Remote(
        val name: String,
        val size: Long,
        val mtime: Long,
        val isDir: Boolean,
    )

    /** 一次操作的结果（ok + HTTP 码 + 给人看的一句话；异常一律折成字符串，不往上抛） */
    data class Out(val ok: Boolean, val code: Int = 0, val msg: String = "")

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            // ★ 大包上传/下载：读超时给足（200MB 在慢网下要几分钟）
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(300, TimeUnit.SECONDS)
            .build()
    }

    private const val PROPFIND_BODY =
        """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:">
  <d:prop>
    <d:displayname/>
    <d:getcontentlength/>
    <d:getlastmodified/>
    <d:resourcetype/>
  </d:prop>
</d:propfind>"""

    // ---------------- 纯函数（单测覆盖） ----------------

    /** 去掉首尾空白与**末尾斜杠**（拼路径时统一加一个） */
    fun normalize(url: String): String = url.trim().trimEnd('/')

    /** 文件名里的保留字符转义（备份名里只有字母数字和 `-._`，这里只是把话说全） */
    fun encodeName(name: String): String = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")

    /**
     * 从 PROPFIND 的 href 里取**最后一段**并 URL 解码。
     * 各种 NAS 会回完整路径（`/dav/backups/nephari-x.zip`，甚至带 scheme+host）⇒ 只认最后一段。
     */
    fun hrefName(href: String): String {
        val noQuery = href.substringBefore('?').substringBefore('#').trim()
        val seg = noQuery.trimEnd('/').substringAfterLast('/')
        return runCatching { java.net.URLDecoder.decode(seg, "UTF-8") }.getOrDefault(seg)
    }

    /** RFC1123（`Wed, 21 Oct 2015 07:28:00 GMT`）→ 毫秒；解不了返回 0（不影响列表能用） */
    fun parseHttpDate(s: String): Long {
        val t = s.trim()
        if (t.isEmpty()) return 0L
        val patterns = arrayOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEE, dd MMM yyyy HH:mm:ss Z",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
        )
        for (p in patterns) {
            val v = runCatching { SimpleDateFormat(p, Locale.US).parse(t)?.time }.getOrNull()
            if (v != null && v > 0) return v
        }
        return 0L
    }

    /**
     * 解 PROPFIND 响应。命名空间前缀各家不同（`d:` / `D:` / 不带）⇒ 一律按"可选前缀"匹配。
     * 跳过：目录本身（`isDir`）与空名。
     */
    fun parseList(xml: String): List<Remote> {
        val out = ArrayList<Remote>()
        val block = Regex(
            "<(?:[A-Za-z0-9_.-]+:)?response\\b[^>]*>(.*?)</(?:[A-Za-z0-9_.-]+:)?response>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val hrefRe = Regex("<(?:[A-Za-z0-9_.-]+:)?href[^>]*>(.*?)</(?:[A-Za-z0-9_.-]+:)?href>", RegexOption.IGNORE_CASE)
        val sizeRe = Regex("<(?:[A-Za-z0-9_.-]+:)?getcontentlength[^>]*>(\\d+)<", RegexOption.IGNORE_CASE)
        val dateRe = Regex("<(?:[A-Za-z0-9_.-]+:)?getlastmodified[^>]*>(.*?)</(?:[A-Za-z0-9_.-]+:)?getlastmodified>", RegexOption.IGNORE_CASE)
        val dirRe = Regex("<(?:[A-Za-z0-9_.-]+:)?collection\\s*/?>", RegexOption.IGNORE_CASE)
        block.findAll(xml).forEach { m ->
            val body = m.groupValues[1]
            val href = hrefRe.find(body)?.groupValues?.get(1) ?: return@forEach
            val name = hrefName(href)
            if (name.isEmpty()) return@forEach
            val isDir = dirRe.containsMatchIn(body)
            val size = sizeRe.find(body)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            val mtime = parseHttpDate(dateRe.find(body)?.groupValues?.get(1).orEmpty())
            out += Remote(name, size, mtime, isDir)
        }
        // ★ 同名去重（有的服务端会多回一条自身）—— 后到的忽略
        return out.distinctBy { it.name }
    }

    /**
     * 轮转该删哪些：只看 `nephari-*.zip`（我们自己的名字），按名字倒序（名字里带时间戳）留前 keep 个。
     * 名字排序 = 时间排序，因为 `stamp` 是 `yyyyMMdd-HHmmss`。
     */
    fun toPrune(entries: List<Remote>, keep: Int): List<String> {
        if (keep <= 0) return emptyList()      // 0 = 不滚
        val ours = entries.filter { !it.isDir && it.name.startsWith("nephari-") && it.name.endsWith(".zip") }
            .sortedByDescending { it.name }
        return if (ours.size <= keep) emptyList() else ours.drop(keep).map { it.name }
    }

    // ---------------- 网络 ----------------

    private fun auth(cfg: Cfg): String? =
        if (cfg.user.isBlank() && cfg.pass.isBlank()) null else Credentials.basic(cfg.user, cfg.pass, Charsets.UTF_8)

    private fun req(cfg: Cfg, url: String, builder: Request.Builder.() -> Unit): Request =
        Request.Builder().url(url).apply {
            auth(cfg)?.let { header("Authorization", it) }
            builder()
        }.build()

    private fun fail(e: Throwable): Out = Out(false, 0, "${e.javaClass.simpleName}: ${e.message ?: "请求失败"}")

    /** 目录是否可达（用 PROPFIND Depth:0 —— 能回 207/200 就算通；401 = 账号密码不对） */
    fun test(cfg: Cfg): Out {
        val url = cfg.base
        if (url.isBlank()) return Out(false, 0, "还没填 WebDAV 地址")
        return runCatching {
            http.newCall(
                req(cfg, url) {
                    method("PROPFIND", PROPFIND_BODY.toRequestBody("application/xml; charset=utf-8".toMediaType()))
                    header("Depth", "0")
                }
            ).execute().use { r ->
                when (r.code) {
                    207, 200 -> Out(true, r.code, "连接成功（HTTP ${r.code}）")
                    401, 403 -> Out(false, r.code, "认证失败（HTTP ${r.code}）—— 用户名/密码或权限不对")
                    404 -> Out(false, r.code, "目录不存在（HTTP 404）—— 地址要看服务端给的 WebDAV 根路径")
                    else -> Out(false, r.code, "服务端回了 HTTP ${r.code}")
                }
            }
        }.getOrElse { fail(it) }
    }

    /** 列目录（只回 `nephari-*` 以外的也能拿到，由调用方筛） */
    fun list(cfg: Cfg): Pair<Out, List<Remote>> {
        val url = cfg.base
        if (url.isBlank()) return Out(false, 0, "还没填 WebDAV 地址") to emptyList()
        return runCatching {
            http.newCall(
                req(cfg, "$url/") {
                    method("PROPFIND", PROPFIND_BODY.toRequestBody("application/xml; charset=utf-8".toMediaType()))
                    header("Depth", "1")
                }
            ).execute().use { r ->
                val body = r.body?.string().orEmpty()
                if (r.code != 207 && r.code != 200) {
                    return Out(false, r.code, "列目录失败（HTTP ${r.code}）") to emptyList()
                }
                val all = parseList(body)
                // ★ 去掉目录本身那条（名字等于 URL 最后一段）
                val selfName = url.substringAfterLast('/')
                Out(true, r.code, "共 ${all.size} 项") to all.filter { it.name != selfName }
            }
        }.getOrElse { fail(it) to emptyList() }
    }

    /** 确保目录存在（MKCOL；已存在 405，按成功算） */
    fun ensureDir(cfg: Cfg): Out {
        val url = cfg.base
        return runCatching {
            http.newCall(req(cfg, "$url/") { method("MKCOL", ByteArray(0).toRequestBody(null)) })
                .execute().use { r ->
                    when (r.code) {
                        in 200..299, 405 -> Out(true, r.code, "目录就绪")
                        401, 403 -> Out(false, r.code, "没有建目录权限（HTTP ${r.code}）")
                        409 -> Out(false, r.code, "上级目录不存在（HTTP 409）")
                        else -> Out(false, r.code, "MKCOL 回了 HTTP ${r.code}")
                    }
                }
        }.getOrElse { fail(it) }
    }

    /** 上传一份字节到 `<目录>/<name>` */
    fun upload(cfg: Cfg, name: String, bytes: ByteArray): Out {
        if (cfg.base.isBlank()) return Out(false, 0, "还没填 WebDAV 地址")
        ensureDir(cfg).let { if (!it.ok) return it }
        return runCatching {
            http.newCall(
                req(cfg, cfg.fileUrl(name)) {
                    put(bytes.toRequestBody("application/zip".toMediaType()))
                }
            ).execute().use { r ->
                when (r.code) {
                    in 200..299 -> Out(true, r.code, "已上传 $name（${human(bytes.size.toLong())}）")
                    401, 403 -> Out(false, r.code, "上传被拒（HTTP ${r.code}）")
                    507 -> Out(false, r.code, "远端空间不足（HTTP 507）")
                    else -> Out(false, r.code, "上传失败（HTTP ${r.code}）")
                }
            }
        }.getOrElse { fail(it) }
    }

    /** 下载（>上限直接拒，别把手机内存撑爆） */
    fun download(cfg: Cfg, name: String, maxBytes: Long = 400L * 1024 * 1024): Pair<Out, ByteArray?> {
        if (cfg.base.isBlank()) return Out(false, 0, "还没填 WebDAV 地址") to null
        return runCatching {
            http.newCall(req(cfg, cfg.fileUrl(name)) { get() }).execute().use { r ->
                if (r.code !in 200..299) return Out(false, r.code, "下载失败（HTTP ${r.code}）") to null
                val len = r.body?.contentLength() ?: -1L
                if (len > maxBytes) return Out(false, r.code, "文件太大（${human(len)}），超过上限") to null
                val b = r.body?.bytes() ?: return Out(false, r.code, "响应为空") to null
                if (b.size > maxBytes) return Out(false, r.code, "文件太大（${human(b.size.toLong())}）") to null
                Out(true, r.code, "已下载 ${human(b.size.toLong())}") to b
            }
        }.getOrElse { fail(it) to null }
    }

    fun delete(cfg: Cfg, name: String): Out {
        if (cfg.base.isBlank()) return Out(false, 0, "还没填 WebDAV 地址")
        return runCatching {
            http.newCall(req(cfg, cfg.fileUrl(name)) { delete() }).execute().use { r ->
                if (r.code in 200..299 || r.code == 404) Out(true, r.code, "已删除 $name")
                else Out(false, r.code, "删除失败（HTTP ${r.code}）")
            }
        }.getOrElse { fail(it) }
    }

    /**
     * 远端轮转：只删我们自己的 `nephari-*.zip`，按 `keep` 留最新的几份。
     * @return 删掉的名字（失败时给已删的部分 + 一句实话）
     */
    fun prune(cfg: Cfg, keep: Int): Pair<Out, List<String>> {
        if (keep <= 0) return Out(true, 0, "不轮转") to emptyList()
        val (o, all) = list(cfg)
        if (!o.ok) return o to emptyList()
        val victims = toPrune(all, keep)
        if (victims.isEmpty()) return Out(true, o.code, "远端 ${all.count { it.name.startsWith("nephari-") }} 份，未超过 $keep") to emptyList()
        val done = ArrayList<String>()
        var last = Out(true, 0, "")
        for (v in victims) {
            val r = delete(cfg, v)
            if (r.ok) done += v else last = r
        }
        return Out(last.ok, last.code, "远端轮转：删 ${done.size} 份" + (if (!last.ok) "（${last.msg}）" else "")) to done
    }

    fun human(b: Long): String = when {
        b >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", b / (1L shl 30).toDouble())
        b >= 1L shl 20 -> String.format(Locale.US, "%.1f MB", b / (1L shl 20).toDouble())
        b >= 1024 -> String.format(Locale.US, "%.0f KB", b / 1024.0)
        else -> "$b B"
    }
}
