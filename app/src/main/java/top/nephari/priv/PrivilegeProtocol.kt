package top.nephari.priv

import org.json.JSONObject
import java.io.InputStream

// ============================================================
// Nephari特权通道 · 协议层（App 侧）  v0.4（2026-09-23 作者）
// ============================================================
// 助手侧（helper v0.4.2-r7.1 dex）的线上格式：
//   能力调用 ： {"cmd":"cap.chroot","arg":"","token":"<hex>"}\n      → {"ok":true,"data":"..."}
//   执行命令 ： {"op":"exec","cmd":"...","timeout_ms":3000,"token":"..."}\n
//              → {"code":124,"out":"","err":"","truncated":false,"timed_out":true}
//
// ★ 起名（作者 2026-09-23 拍板）：这是**另一个项目 nephari**（类 Operit），包名 top.nephari；
//   助手（root 那套）是**两个项目共用的一份**，所以 socket / token 名由 App 传给它：
//   socket = <filesDir>/nephari.sock      token = <filesDir>/.nephari_token
// ============================================================

enum class Wire { LINE_JSON, LENGTH_PREFIX }

object PrivilegeProtocol {

    /** 线上编码；助手 dex 版吃行 JSON（LENGTH_PREFIX 留作将来换 framing） */
    var PROTOCOL: Wire = Wire.LINE_JSON

    /** 线上 socket / token 名（nephari 项目自成一套；助手是共用的，名字由 App 传过去） */
    const val SOCK_NAME = "nephari.sock"
    const val TOKEN_NAME = ".nephari_token"

    data class Request(val cmd: String, val arg: String = "")

    data class Response(val ok: Boolean, val data: String?, val error: String?) {
        val isSuccess: Boolean get() = ok
        override fun toString(): String = if (ok) "OK: ${data?.trim()}" else "ERR: $error"

        companion object {
            fun parse(line: String): Response = runCatching {
                val j = JSONObject(line)
                Response(
                    j.optBoolean("ok", false),
                    j.optString("data").ifEmpty { null },
                    j.optString("error").ifEmpty { null }
                )
            }.getOrElse { Response(false, null, "bad json: $line") }

            fun fail(msg: String) = Response(false, null, msg)
            /** ★ 2026-11-27：su 后端直接产响应（不再有 helper 的 JSON 线上格式） */
            fun ok(data: String?) = Response(true, data, null)
        }
    }

    /** exec op 的响应（助手侧是独立格式，不带 ok/error 包装） */
    data class ExecResult(
        val code: Int,
        val out: String,
        val err: String,
        val truncated: Boolean,
        val timedOut: Boolean,
    ) {
        val isSuccess: Boolean get() = code == 0 && !timedOut

        companion object {
            fun parse(line: String): ExecResult = runCatching {
                val j = JSONObject(line)
                ExecResult(
                    j.optInt("code", -1),
                    j.optString("out"),
                    j.optString("err"),
                    j.optBoolean("truncated", false),
                    j.optBoolean("timed_out", false)
                )
            }.getOrElse { ExecResult(-1, "", "bad json: $line", false, false) }
        }
    }

    /** 能力请求体 */
    fun encode(req: Request, token: String): ByteArray {
        val json = JSONObject().apply {
            put("cmd", req.cmd)
            put("arg", req.arg)
            put("token", token)
        }.toString()
        return frame(json)
    }

    /** 执行请求体（★ 助手侧 op=exec，超时单位毫秒） */
    fun encodeExec(cmd: String, timeoutMs: Long, token: String,
                   mountPlan: String? = null, planSig: String? = null,
                   netOff: Boolean = false): ByteArray {
        val json = JSONObject().apply {
            put("op", "exec")
            put("cmd", cmd)
            put("timeout_ms", timeoutMs)
            put("token", token)
            // ★ 文件进出口：挂载清单 + 签名（**清单只由 App 在用户设置页保存后下发**；helper 验签）
            if (!mountPlan.isNullOrBlank()) { put("mount_plan", mountPlan); put("plan_sig", planSig ?: "") }
            // ★★ r186：沙盒网络开关 —— true 时 helper 起沙盒时加 `unshare -n`（新 netns ⇒ 无网）
            if (netOff) put("net_off", true)
        }.toString()
        return frame(json)
    }

    private fun frame(json: String): ByteArray = when (PROTOCOL) {
        Wire.LINE_JSON -> (json + "\n").toByteArray(Charsets.UTF_8)
        Wire.LENGTH_PREFIX -> {
            val body = json.toByteArray(Charsets.UTF_8)
            val out = ByteArray(4 + body.size)
            out[0] = (body.size ushr 24).toByte()
            out[1] = (body.size ushr 16).toByte()
            out[2] = (body.size ushr 8).toByte()
            out[3] = body.size.toByte()
            System.arraycopy(body, 0, out, 4, body.size)
            out
        }
    }

    /**
     * 读一条响应（一行一条；带超时时靠 socket 的 soTimeout 兜）。
     *
     * ★★ r184 修 bug（中文/emoji 乱码，2026-09-27）：
     *   旧实现把每个**字节**用 `b.toChar()` 拼成 String —— Int(0..255).toChar() 得到的是
     *   该码点的字符，**等于按 Latin-1 / ISO-8859-1 解码** ✗。助手侧吐的明明是正确 UTF-8
     *   （`python3 -c "print('中文ABC')" | od` 看得到 `e4 b8 ad …`），可 App 这边
     *   `e4`→`ä`、`b8`→`¸`、`ad`→`\xad` ⇒ 回执成了 `ä¸æ\x96\x87ABC`。
     *   ⇒ 改为：**先按字节收进缓冲，整行再按 UTF-8 解码** ✓（行内不会出现 ASCII 换行，安全）。
     *   影响面：走 helper 的【所有】回执 —— 沙盒 `sandbox_exec`（chroot）＋ `host_*`（宿主面）
     *   都经这里；adb 档（ShellBinderHub，Binder String）本来就是 UTF-16，不受影响。
     */
    fun readLine(reader: InputStream, maxBytes: Int = 1 shl 21): String? {
        val buf = java.io.ByteArrayOutputStream(512)
        var n = 0
        while (true) {
            val b = reader.read()
            if (b == -1) return if (n == 0) null else String(buf.toByteArray(), Charsets.UTF_8)
            if (b == '\n'.code) return String(buf.toByteArray(), Charsets.UTF_8)
            buf.write(b)
            if (++n > maxBytes) return String(buf.toByteArray(), Charsets.UTF_8)
        }
    }
}
