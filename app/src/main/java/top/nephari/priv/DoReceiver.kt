package top.nephari.priv

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * ★ 管理员档（DeviceOwner）的 admin 组件 —— **App 自己**（不走助手）
 *
 * 做法参考**我们自己的探针** `share/doprobe-20260926/src/doprobe/`（`DoReceiver`）—— 复用它的做法，
 * **不借第三方**（Dhizuku 那类是别人的 DPC，已卸载、不引）。
 *
 * 装成 DO 的唯一途径（干净机 · 无账号 · 单用户）：
 *   `adb shell dpm set-device-owner --user 0 top.nephari/.priv.DoReceiver`
 * 撤掉（非 testOnly 撤不掉）：
 *   `su -c 'rm -f /data/system/device_owner_2.xml /data/system/device_policies.xml' && reboot`
 *
 * ★ 本类只做"登记事件"，**具体能力在 [DoExecutor]**（App 直接调 DevicePolicyManager）。
 */
class DoReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        Log.i(TAG, "EVENT admin-enabled")
    }

    override fun onDisabled(context: Context, intent: Intent) {
        Log.i(TAG, "EVENT admin-disabled")
    }

    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "EVENT do-receiver action=" + (intent.action ?: "null"))
        super.onReceive(context, intent)
    }

    companion object {
        const val TAG = "NephariDo"
    }
}
