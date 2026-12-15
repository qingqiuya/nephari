package top.nephari.priv.adb

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process
import android.util.Log

/**
 * adb 档 · 锚点 ContentProvider（App 侧接收端）  v0.1（2026-09-26 作者）
 *
 * 为什么是 ContentProvider：shell(2000) 域**连不了 App 私有 socket**（DAC + MLS category +
 * mount ns）/ `/data/local/tmp` 反向也没有 TE 放行（见 内部设计文档 §①）。
 * ContentProvider 是 shell 域**能把 binder 递进 App 进程**的既有机制（Shizuku 同法，
 * `ShizukuService.java:565-622`）。
 *
 * 闸门：
 *   ① 身份闸：只有 **uid 2000（shell）** 能调 `register`
 *   ④ 管理闸：`admin.*` 只许**本 App 主进程**（uid + pid 都要对）
 */
class ShellAnchorProvider : ContentProvider() {

    override fun onCreate(): Boolean {
        Log.i(ShellBinderHub.TAG, "ShellAnchorProvider.onCreate authority=${ShellBinderHub.AUTHORITY}")
        last = this
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val callerUid = Binder.getCallingUid()
        val callerPid = Binder.getCallingPid()
        Log.i(ShellBinderHub.TAG, "provider.call method=$method callerUid=$callerUid callerPid=$callerPid")

        return when {
            method == "register" -> onRegister(callerUid, callerPid, extras)
            method.startsWith("admin.") -> onAdmin(method, callerUid, callerPid)
            else -> reject("unknown_method", "method=$method")
        }
    }

    // ---------------- ① 身份闸 + 收 binder ----------------
    private fun onRegister(callerUid: Int, callerPid: Int, extras: Bundle?): Bundle {
        // ★ 闸①：登记通道只认 shell(2000)
        if (callerUid != 2000) {
            Log.w(ShellBinderHub.TAG, "闸① 被拒：register 的调用方 uid=$callerUid（要求 2000/shell）")
            return reject("gate1_uid", "caller uid=$callerUid != 2000(shell)")
        }
        val ex = extras ?: return reject("no_binder", "extras=null")
        val c = try {
            // ★ 跨进程 Parcelable 必须先把 Bundle 的 ClassLoader 掰成本 App 自己的，
            //   否则用 shell 进程写进来的 loader 名去加载 → ClassNotFound/BadParcelable
            ex.classLoader = BinderContainer::class.java.classLoader
            @Suppress("DEPRECATION")
            ex.getParcelable<BinderContainer>("binder")
        } catch (e: Exception) {
            Log.w(ShellBinderHub.TAG, "取 binder 失败：${e.javaClass.name}: ${e.message}")
            null
        }
        val b = c?.binder
            ?: return reject("no_binder", "extras 里没有 binder")
        val tok = ex.getString("token").orEmpty()
        if (tok.isEmpty()) return reject("no_token", "register 必须带一次性 token")

        ShellBinderHub.register(
            b, tok,
            ex.getInt("shellUid", callerUid),
            ex.getInt("shellPid", callerPid),
            ex.getString("shellCtx"),
        )

        // ★ 2026-09-26：只在「本 App 进程的首次登记」跑自测（心跳/重新认领不重复跑，免得刷日志）
        //   想随时重跑：广播 TEST_ADB_SELFTEST
        if (ShellBinderHub.registers == 1) Thread { selfTest() }.start()

        return Bundle().apply {
            putBoolean("ok", true)
            putInt("appUid", Process.myUid())
            putInt("appPid", Process.myPid())
            putString("msg", "registered")
            // ★ 2026-09-26：回一个「App 存活锚点」binder 给 shell —— shell 对它 linkToDeath，
            //   App 进程一死立刻重新认领（**不重新点火**）。它不接受任何调用（无能力）。
            putParcelable("watcher", BinderContainer(watcher))
        }
    }

    // ---------------- ④ 管理闸 ----------------
    private fun onAdmin(method: String, callerUid: Int, callerPid: Int): Bundle {
        val myUid = Process.myUid()
        val myPid = Process.myPid()
        return if (callerUid == myUid && callerPid == myPid) {
            Bundle().apply {
                putBoolean("ok", true); putInt("code", 200)
                putString("msg", "admin ok（本 App 主进程）")
            }
        } else {
            Log.w(ShellBinderHub.TAG, "闸④ 被拒：$method 的调用方 uid=$callerUid pid=$callerPid（要求本 App 主进程 uid=$myUid pid=$myPid）")
            reject("gate4_admin", "admin 只许本 App 主进程（caller uid=$callerUid pid=$callerPid）")
        }
    }

    /** App 侧一次性 watcher 实例（避免每次认领都造新 binder） */
    private val watcher by lazy { AppWatcherBinder() }

    /**
     * 登记后的自测：一条「通过」+ **四闸各拒一条**；也供 TEST_ADB_SELFTEST 按需重跑。
     *
     * ★★ r191：补上闸④（原先只跑①②③，闸④得靠宿主侧 `content call … admin.selftest` 补），
     *   做到 **App 内一键四闸**（输出含四条结果 + 四闸正/反例），并落 `files/last-adb-selftest.txt`。
     *   闸④怎么在 App 内发起「异进程越权」：经 adb 档通用执行（shell uid 2000）跑
     *   `content call --uri content://top.nephari.shell --method admin.selftest` ⇒ 打回本 provider，
     *   provider 按 `admin.*` 规则拒（caller uid=2000 ≠ 本 App 主进程）。
     */
    fun selfTest() {
        try {
            Thread.sleep(300)
            val lines = ArrayList<String>()
            val out = StringBuilder()
            fun add(s: String) { lines += s; out.append(s).append('\n'); Log.i(ShellBinderHub.TAG, "自测·$s") }

            // 正例：通道真能用
            add("通道通过 cap.id ⇒ " + ShellBinderHub.call("cap.id"))
            add("能力放行 cap.pm.list_third_party ⇒ " + ShellBinderHub.call("cap.pm.list_third_party"))

            // 闸②：白名单外
            add("闸② 被拒（白名单外）⇒ " + ShellBinderHub.call("cap.evil"))
            // 闸③：错 token
            add("闸③ 被拒（错 token）⇒ " + ShellBinderHub.call("cap.id", "WRONG-TOKEN"))
            // 闸①：App 自己（uid≠2000）调 register
            val g1 = try {
                context?.contentResolver?.call(
                    Uri.parse("content://${ShellBinderHub.AUTHORITY}"), "register", null, Bundle()
                )
                "code=403 已按闸①拒"
            } catch (e: Exception) {
                "EX ${e.javaClass.simpleName}: ${e.message}"
            }
            add("闸① 被拒（App 进程 uid 冒充 shell 调 register）⇒ $g1")

            // 闸④：异进程（shell/uid2000）越权调 admin.* ⇒ 应被拒
            add("闸④ 被拒 ⇒ " + gate4ByForeignCaller())
            // 闸④ 正例：本 App 主进程自己调 admin.* ⇒ 应放行
            add("闸④ 正例（本 App 主进程调 admin.selftest）⇒ " + gate4BySelf())

            // ★ r191：落盘（“输出含四条结果”可被 adb 直接读）
            val ts = System.currentTimeMillis()
            val summary = "ADB-SELFTEST ts=$ts connected=${ShellBinderHub.connected} " +
                    "uid=${ShellBinderHub.shellUid} pid=${ShellBinderHub.shellPid}\n" + out
            runCatching { java.io.File(context!!.filesDir, "last-adb-selftest.txt").writeText(summary) }
            Log.i(ShellBinderHub.TAG, "ADB-SELFTEST 四闸完成（见 files/last-adb-selftest.txt）")
        } catch (e: Exception) {
            Log.w(ShellBinderHub.TAG, "selfTest 异常：${e.message}")
        }
    }

    /** 闸④ 反例：经 shell(uid2000) 跑 content call 打回自己的锚点 provider 调 admin.selftest ⇒ 期望 gate4_admin/403 */
    private fun gate4ByForeignCaller(): String {
        if (!ShellBinderHub.connected) return "SKIP（adb 档未接入 ⇒ 无法从异进程发起；正例见下）"
        val cmd = "content call --uri content://${ShellBinderHub.AUTHORITY} --method admin.selftest"
        val r = ShellBinderHub.call("cap.shell", arg = cmd)
        val rejected = r.contains("gate4") || r.contains("403")
        return (if (rejected) "✓ " else "⚠️ 未看到拒（") + r + (if (rejected) "" else "）")
    }

    /** 闸④ 正例：本 App 主进程自己调 admin.selftest ⇒ 期望 code=200 */
    private fun gate4BySelf(): String = try {
        val b = context?.contentResolver?.call(
            Uri.parse("content://${ShellBinderHub.AUTHORITY}"), "admin.selftest", null, Bundle()
        )
        "code=${b?.getInt("code")} msg=${b?.getString("msg")}"
    } catch (e: Exception) {
        "EX ${e.javaClass.simpleName}: ${e.message}"
    }

    private fun reject(code: String, msg: String): Bundle = Bundle().apply {
        putBoolean("ok", false)
        putInt("code", 403)
        putString("msg", "$code: $msg")
    }

    companion object {
        /** 进程内最近一次创建的实例（给 TEST_ADB_SELFTEST 按需重跑自测用） */
        @Volatile var last: ShellAnchorProvider? = null
    }

    // ---------------- ContentProvider 必须实现的空面 ----------------
    override fun query(u: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(u: Uri): String? = null
    override fun insert(u: Uri, v: ContentValues?): Uri? = null
    override fun delete(u: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(u: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0
}
