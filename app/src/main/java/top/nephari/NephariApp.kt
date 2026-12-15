package top.nephari

import android.app.Application
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ★★ r294（0.8.56-importfix）：**全局未捕获异常落盘** —— 以后再崩，栈直接留在 App 私有目录，
 *   作者把文件给作者即可（不用再靠 adb logcat 远程复现）。
 *
 * 口径：
 *   · 装 `Thread.setDefaultUncaughtExceptionHandler`，**保留**原处理器（写完文件再交回去，✗ 不吞异常）
 *   · ★ 只写 **时间 / 线程名 / 版本 / 机型 + 完整栈**，✗ **不含会话正文、✗ 不含隐私、✗ 不含密钥**
 *   · 落点 `filesDir/crash-<ts>.txt`（App 私有目录；adb 有 root / 或走 App 内导出都能拿）
 *   · 只保留最近 10 份，✗ 不无限堆盘
 */
class NephariApp : Application() {

    override fun onCreate() {
        super.onCreate()
        appCtx = applicationContext          // ★ 2026-12-04：工具层（生图落盘）需要的 App 上下文
        installCrashLogger()
        installVisibility()
    }

    /**
     * ★★ r318：维护「App 在不在前台」—— 供"回复完成通知"判断要不要弹。
     *   用**活动计数**（onActivityStarted/onActivityStopped），比 ProcessLifecycleOwner 少一个依赖。
     */
    private fun installVisibility() {
        registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) {
                top.nephari.notif.AppVisibility.startedActivities++
            }

            override fun onActivityStopped(activity: android.app.Activity) {
                if (top.nephari.notif.AppVisibility.startedActivities > 0) {
                    top.nephari.notif.AppVisibility.startedActivities--
                }
            }

            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {}
            override fun onActivityResumed(activity: android.app.Activity) {}
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })
    }

    private fun installCrashLogger() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { dumpCrash(t, e) }
            // ★ 交回原处理器（→ 系统默认的 FATAL EXCEPTION 打印 ＋ 进程退出），✗ 不自己吞掉
            if (prev != null) prev.uncaughtException(t, e)
            else android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    private fun dumpCrash(t: Thread, e: Throwable) {
        val sw = StringWriter()
        e.printStackTrace(PrintWriter(sw))
        val fmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
        val f = File(filesDir, "crash-${fmt.format(Date())}.txt")
        runCatching {
            f.writeText(
                buildString {
                    append("time=").append(Date()).append('\n')
                    append("thread=").append(t.name).append('\n')
                    append("app=").append(BuildConfig.VERSION_NAME)
                        .append(" (vc ").append(BuildConfig.VERSION_CODE).append(")\n")
                    append("device=").append(android.os.Build.MODEL)
                        .append(" · Android ").append(android.os.Build.VERSION.RELEASE)
                        .append(" (sdk ").append(android.os.Build.VERSION.SDK_INT).append(")\n")
                    append("---- stack ----\n")
                    append(sw.toString())
                }
            )
            Log.e(TAG, "★ 已落盘崩溃栈：${f.absolutePath}")
        }
        // ★ 只留最近 10 份
        runCatching {
            filesDir.listFiles { _, n -> n.startsWith("crash-") && n.endsWith(".txt") }
                ?.sortedByDescending { it.name }?.drop(10)?.forEach { it.delete() }
        }
    }

    companion object {
        const val TAG = "NephariCrash"

        /**
         * ★★ 2026-12-04（生图）：**App 级上下文** —— 工具层（`ToolRegistry.runTool`）拿不到
         *   Activity/Service 的 Context，而生图要把图片落到 `filesDir/gen/`。
         *   ★ 存的是 `applicationContext`（不会泄漏、与 `LocalTools.init` 同一口径，只是永远有值）。
         *   ★ 拿不到（null）⇒ 调用方**如实失败**，✗ 不静默换到别的目录。
         */
        @Volatile
        private var appCtx: android.content.Context? = null

        fun appContext(): android.content.Context? = appCtx
    }
}
