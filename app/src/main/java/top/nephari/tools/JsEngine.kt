package top.nephari.tools

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.time.Duration.Companion.milliseconds

/**
 * 本地工具 `local_js` 的引擎实现 —— QuickJS（native）最小 JS 能力
 *
 * 缘起：spike `~/nephari-js-spike`（versionCode 900 / 0.9.0-jsspike）验过「值得加」，
 *   作者 2026-09-27 03:28「js 可以落主线 这东西可以轻量调用也不错 给模型一个选择」⇒ 落主线。
 *
 * 依赖：`io.github.dokar3:quickjs-kt:1.0.15`（Android 变体解析到 `quickjs-kt-android` AAR，
 *       内含 libquickjs.so：arm64-v8a 924,936B；arm64 的 LOAD align = 0x4000 ⇒ 满足 16KB 对齐）。
 *
 * 限额：内存 64MB · 栈 256KB · 单次 10s（`evaluationTimeoutMillis` + `withTimeoutOrNull` 双保险）
 *   · console 日志 ≤64KB · 返回值 ≤1MB · 返回值统一落成文本（对象走 JSON 序列化 ⇒ 防绕过上限）。
 *
 * 隔离口径（写进工具描述，别让模型误判）：JS 跑在**本 App 进程内**（无新进程 / 无 chroot），
 *   **不是隔离层** —— 没有文件系统 / 网络 / 宿主 API，只有纯计算 + 一个被接管的 console。
 *   要碰手机 / 读文件 / 联网 ⇒ 走沙盒（`exec`）与 `host_*`，✗ 不是这里。
 *
 * 2026-12-06 重写：JS 侧脚手架整段另写（原实现沿用了外部的同名注入脚本）。
 *   新结构是**单向回传**：JS 只把 `(级别, 一行文本)` 抛回 Kotlin，格式化/截断/组装全在宿主侧做；
 *   求值结果也走 `JSON.stringify` 结构化包一层回传，不再依赖「裸字符串 + null」判空。
 */
object JsEngine {

    const val TIMEOUT_MS = 10_000L
    const val MEMORY_LIMIT = 64L * 1024 * 1024
    const val MAX_STACK = 256L * 1024
    const val LOG_CAP = 64 * 1024
    const val RESULT_CAP = 1024 * 1024

    /** 一次求值的结果（ok/耗时/结果/日志/错误分类） */
    class Outcome(
        val ok: Boolean,
        val result: String?,
        val logs: String?,
        val ms: Long,
        /** ok | timeout | oom | error */
        val kind: String,
        val error: String? = null,
    )

    /** 给模型工具用（阻塞；返回 JSON 文本） */
    fun evalBlocking(code: String): String {
        val o = runBlocking { eval(code) }
        return JSONObject().apply {
            put("ok", o.ok)
            put("kind", o.kind)
            put("ms", o.ms)
            put("result", o.result ?: JSONObject.NULL)
            put("logs", o.logs ?: JSONObject.NULL)
            if (o.error != null) put("error", o.error)
        }.toString()
    }

    /**
     * 核心：起一个 QuickJS 运行时（用完即关），带全套限额跑一段 JS。
     *
     * @param timeoutMillis 双保险里的宿主侧上限；引擎自己的 `evaluationTimeoutMillis` 同步设成一样
     */
    suspend fun eval(code: String, timeoutMillis: Long = TIMEOUT_MS): Outcome {
        val startedAt = System.currentTimeMillis()
        fun sinceStart() = System.currentTimeMillis() - startedAt

        // —— 日志收集：宿主侧统一格式化与截断 ——
        val collected = StringBuilder()
        var saturated = false
        fun logText(): String? {
            if (collected.isEmpty()) return null
            return collected.toString() + if (saturated) "\n[Logs truncated]" else ""
        }
        fun pushLog(tag: String, body: String) {
            val room = LOG_CAP - collected.length
            if (room <= 0) { saturated = true; return }
            val rendered = if (collected.isEmpty()) "[$tag] $body" else "\n[$tag] $body"
            if (rendered.length <= room) {
                collected.append(rendered)
            } else {
                collected.append(rendered.substring(0, room))
                saturated = true
            }
        }

        val timeoutMsg = "脚本运行超过 ${timeoutMillis}ms，已中止"

        return try {
            val raw = withTimeoutOrNull(timeoutMillis.milliseconds) {
                quickJs(Dispatchers.Default) {
                    memoryLimit = MEMORY_LIMIT
                    maxStackSize = MAX_STACK
                    evaluationTimeoutMillis = timeoutMillis
                    // 宿主入口：JS 侧的 console 每行只回传「级别 + 文本」，不让它自己拼前缀
                    function("__nfPost") { args ->
                        pushLog(args[0] as String, args[1] as String)
                    }
                    evaluate<String?>(bootstrap(code))
                }
            }
            when (raw) {
                null -> Outcome(false, null, logText(), sinceStart(), "timeout", timeoutMsg)
                else -> unpack(raw, logText(), sinceStart())
            }
        } catch (_: QuickJsInterruptedException) {
            Outcome(false, null, logText(), sinceStart(), "timeout", timeoutMsg)
        } catch (e: QuickJsException) {
            val detail = e.message ?: "脚本执行失败"
            val probe = detail.lowercase()
            val kind = if (
                "out of memory" in probe || "memory limit" in probe || "allocation failed" in probe
            ) "oom" else "error"
            Outcome(false, null, logText(), sinceStart(), kind, detail.take(LOG_CAP))
        }
    }

    /** ★ 供自检钩子量「引擎初始化」耗时：显式 create + close 一次 */
    fun engineInitOnce(): Long {
        val t = System.currentTimeMillis()
        val q = QuickJs.create(Dispatchers.Default)
        q.memoryLimit = MEMORY_LIMIT
        q.maxStackSize = MAX_STACK
        q.evaluationTimeoutMillis = TIMEOUT_MS
        val ms = System.currentTimeMillis() - t
        q.close()
        return ms
    }

    // ────────────────────────────────────────────────────────────────────────
    // JS 侧脚手架：只做三件事 —— 接管 console、包一层 try、把结果结构化成 JSON 回传
    // 说明：结果序列化必须留在被计时的 JS 里执行，否则对象 getter / toJSON 会拖到
    //      计时窗口之外跑，等于给了绕过上限的口子。
    // ────────────────────────────────────────────────────────────────────────

    private fun bootstrap(code: String): String = """
        (() => {
          const post = globalThis.__nfPost;
          delete globalThis.__nfPost;

          const show = (v) => {
            if (v === null || v === undefined) return String(v);
            const t = typeof v;
            if (t !== 'object' && t !== 'function' && t !== 'symbol') return String(v);
            try {
              const s = JSON.stringify(v);
              return s === undefined ? String(v) : s;
            } catch (_) {
              try { return String(v); } catch (_) { return '[unprintable]'; }
            }
          };

          const tags = { log: 'LOG', info: 'INFO', warn: 'WARN', error: 'ERROR', debug: 'DEBUG' };
          const sink = {};
          for (const name in tags) {
            sink[name] = function () {
              let text = '';
              for (let i = 0; i < arguments.length; i += 1) {
                text += (i === 0 ? '' : ' ') + show(arguments[i]);
              }
              if (text.length > $LOG_CAP) text = text.slice(0, $LOG_CAP) + ' [cut]';
              post(tags[name], text);
            };
          }
          globalThis.console = sink;

          let value;
          try {
            value = (0, eval)(${JSONObject.quote(code)});
          } catch (err) {
            return JSON.stringify({ fail: String((err && err.message) || err) });
          }
          if (value === null || value === undefined) return JSON.stringify({ value: null });

          const body = show(value);
          if (typeof body === 'string' && body.length > $RESULT_CAP) {
            return JSON.stringify({ fail: 'result exceeds output limit (' + body.length + ' chars)' });
          }
          return JSON.stringify({ value: body === undefined ? null : String(body) });
        })()
    """.trimIndent()

    /** 拆 JS 回传的 `{value}` / `{fail}` 信封 */
    private fun unpack(raw: String, logs: String?, ms: Long): Outcome {
        val envelope = runCatching { JSONObject(raw) }.getOrNull()
            ?: return Outcome(false, null, logs, ms, "error", "脚本执行失败")
        if (envelope.has("fail")) {
            val why = envelope.optString("fail", "脚本执行失败")
            return Outcome(false, null, logs, ms, "error", why.take(LOG_CAP))
        }
        val text = if (envelope.isNull("value")) null else envelope.optString("value", "")
        return Outcome(true, text, logs, ms, "ok")
    }
}
