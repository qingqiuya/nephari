package top.nephari.priv

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageInstaller
import android.util.Log
import java.io.File
import java.io.FileInputStream

/**
 * ★★ 管理员档（DeviceOwner）执行体 —— **App 自己直接调 `DevicePolicyManager`，不走助手** ✓
 *
 * 规格：内部设计文档「落架构」那一节
 *   · su / adb  ⇒ 走【助手进程】
 *   · ★ 管理员  ⇒ 【不走助手】—— App 自己直接调系统 API
 *
 * 判据（规格原文）：`dpm.isDeviceOwnerApp(自己包名)` 为真才启用这档。
 *
 * 做法**复用我们自己的探针** `share/doprobe-20260926/src/doprobe/CmdReceiver.java`
 * （那是我们自己写的 ✓）；**不搬第三方** ✗、不借 Dhizuku ✗。
 *
 * 能力边界（实测口径，见 内部设计文档）：
 *   ✅ 静默装卸 / 隐藏冻结 / 授予权限 / 设备策略（相机·锁屏）/ 开机自启
 *   △ 改系统设置 = **仅系统白名单键**（这台 ROM 实测能改 7 个；**任意键会被拒**）
 *   ✗ 截屏 / 输入注入 / dumpsys 界面（**没眼睛没手**）
 */
object DoExecutor {

    const val TAG = "NephariDo"

    data class R(val ok: Boolean, val detail: String)

    private fun dpm(ctx: Context): DevicePolicyManager? =
        ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager

    private fun admin(ctx: Context): ComponentName = ComponentName(ctx, DoReceiver::class.java)

    /** ★ 判据：本 App 是不是 DeviceOwner（为真才启用管理员档） */
    fun isDeviceOwner(ctx: Context): Boolean =
        runCatching { dpm(ctx)?.isDeviceOwnerApp(ctx.packageName) == true }.getOrDefault(false)

    /** 这台机器上已实测「能吃上」的白名单键（提示用；能不能改以**当场返回**为准） */
    private val KNOWN_GLOBAL = setOf(
        "stay_on_while_plugged_in", "wifi_on", "adb_enabled",
        "development_settings_enabled", "auto_time", "auto_time_zone",
    )
    private val KNOWN_SECURE = setOf("skip_first_use_hints")

    // ---------------- 管理类能力（App 直接调 DPM） ----------------

    /** 静默装 APK（PackageInstaller 无确认 —— 与探针同法） */
    fun install(ctx: Context, apkPath: String): R {
        val d = dpm(ctx) ?: return R(false, "无 DevicePolicyManager")
        if (!isDeviceOwner(ctx)) return R(false, "不是 DeviceOwner")
        val f = File(apkPath)
        if (!f.exists()) return R(false, "文件不存在：$apkPath")
        return runCatching {
            val pi = ctx.packageManager.packageInstaller
            val sp = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            val sid = pi.createSession(sp)
            val s = pi.openSession(sid)
            try {
                val len = f.length()
                FileInputStream(f).use { ins ->
                    s.openWrite("base.apk", 0, len).use { out ->
                        val buf = ByteArray(65536)
                        while (true) { val n = ins.read(buf); if (n <= 0) break; out.write(buf, 0, n) }
                        s.fsync(out)
                    }
                }
                s.commit(pendingCommit(ctx))
                R(true, "install 已提交 session=$sid bytes=$len（管理员档 · 无确认）")
            } finally { runCatching { s.close() } }
        }.getOrElse { R(false, "install 异常：${it.javaClass.simpleName}: ${it.message}") }
    }

    fun uninstall(ctx: Context, pkg: String): R {
        if (!isDeviceOwner(ctx)) return R(false, "不是 DeviceOwner")
        return runCatching {
            ctx.packageManager.packageInstaller
                .uninstall(pkg, pendingCommit(ctx))
            R(true, "uninstall 已请求 pkg=$pkg（管理员档）")
        }.getOrElse { R(false, "uninstall 异常：${it.message}") }
    }

    fun setHidden(ctx: Context, pkg: String, hide: Boolean): R {
        val d = dpm(ctx) ?: return R(false, "无 DevicePolicyManager")
        return runCatching {
            val r = d.setApplicationHidden(admin(ctx), pkg, hide)
            R(r, "setApplicationHidden($pkg,$hide)=$r")
        }.getOrElse { R(false, "setApplicationHidden 异常：${it.message}") }
    }

    fun setPermissionGrantState(ctx: Context, pkg: String, perm: String, granted: Boolean): R {
        val d = dpm(ctx) ?: return R(false, "无 DevicePolicyManager")
        val state = if (granted) DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
                    else DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED
        return runCatching {
            val r = d.setPermissionGrantState(admin(ctx), pkg, perm, state)
            R(r, "setPermissionGrantState($pkg,$perm,${if (granted) "GRANTED" else "DENIED"})=$r")
        }.getOrElse { R(false, "setPermissionGrantState 异常：${it.message}") }
    }

    fun setCameraDisabled(ctx: Context, off: Boolean): R {
        val d = dpm(ctx) ?: return R(false, "无 DevicePolicyManager")
        return runCatching { d.setCameraDisabled(admin(ctx), off); R(true, "setCameraDisabled($off)=ok") }
            .getOrElse { R(false, "setCameraDisabled 异常：${it.message}") }
    }

    fun setKeyguardDisabled(ctx: Context, off: Boolean): R {
        val d = dpm(ctx) ?: return R(false, "无 DevicePolicyManager")
        return runCatching {
            val r = d.setKeyguardDisabled(admin(ctx), off)
            R(r, "setKeyguardDisabled($off)=$r")
        }.getOrElse { R(false, "setKeyguardDisabled 异常：${it.message}") }
    }

    /**
     * 改系统设置（**仅白名单键**）。
     * ★ 关键口径：**不是"不能改设置"，是"只能改系统白名单里的键"**。
     *   非白名单键 ⇒ 系统当场抛 `SecurityException: device owners cannot update <key>`
     *   ⇒ 由 [top.nephari.exec.TierRouter] 往下滚到 su / adb。
     */
    fun setSetting(ctx: Context, ns: String, key: String, value: String): R {
        val d = dpm(ctx) ?: return R(false, "无 DevicePolicyManager")
        if (!isDeviceOwner(ctx)) return R(false, "不是 DeviceOwner")
        return runCatching {
            when (ns) {
                "global" -> d.setGlobalSetting(admin(ctx), key, value)
                "secure" -> d.setSecureSetting(admin(ctx), key, value)
                "system" -> d.setSystemSetting(admin(ctx), key, value)
                else -> return R(false, "未知 namespace：$ns")
            }
            val known = (ns == "global" && key in KNOWN_GLOBAL) || (ns == "secure" && key in KNOWN_SECURE)
            R(true, "set${ns.replaceFirstChar { it.uppercase() }}Setting($key=$value)=ok" +
                if (known) "（本机实测白名单键）" else "（非实测白名单键，居然过了）")
        }.getOrElse {
            // 系统原话原样带出去（验收要看原话）
            val cap = ns.replaceFirstChar { c -> c.uppercase() }
            R(false, "set${cap}Setting($key) 被拒：" +
                (it.message ?: it.javaClass.simpleName))
        }
    }

    private fun pendingCommit(ctx: Context): android.content.IntentSender {
        val res = android.content.Intent(ctx, DoCommitReceiver::class.java)
            .setAction("top.nephari.DO_COMMIT")
        return android.app.PendingIntent.getBroadcast(
            ctx, 0, res,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE,
        ).intentSender
    }

    /** 一句话现状（给 UI / 日志） */
    fun statusLine(ctx: Context): String =
        if (isDeviceOwner(ctx)) "管理员档：本 App 就是 DeviceOwner ✓（可直接调 DevicePolicyManager）"
        else "管理员档：本 App 不是 DeviceOwner ✗（这档不可用）"
}
