package top.nephari.engine

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * ★★ r289：附加段里的「蓝牙」一行 —— 告诉模型**蓝牙开没开**（跟「网络」行并排）。
 *   · 取**当下真实状态**：`BluetoothAdapter.isEnabled` ⇒ `蓝牙：已开` / `蓝牙：已关` / `蓝牙：不可用（本机没有适配器）`
 *   · ⚙ 已连设备数：需 **`BLUETOOTH_CONNECT`**（API 31+）—— ★ 没授权 ⇒ 只写 `未授权`（✗ 不谎报成"已关"、✗ 不偷偷申请）
 *   · ★ ✗ 不扫描周边设备（那是 `BLUETOOTH_SCAN`＋「用户主动找设备」的动作，✗ 不塞进每轮附加段）
 *   · ★ ✗ 不给 MAC / 设备地址 · ✗ 不写日志 · ✗ 不进备份 · 读不到/异常 ⇒ **`未知`**
 */
object BluetoothLine {

    fun now(ctx: Context?): String {
        val c = ctx ?: return "蓝牙：未知"
        return runCatching {
            val ad = runCatching { BluetoothAdapter.getDefaultAdapter() }.getOrNull()
                ?: return@runCatching "蓝牙：不可用（本机没有适配器）"
            val on = runCatching { ad.isEnabled }.getOrNull()
                ?: return@runCatching "蓝牙：未知"
            if (!on) return@runCatching "蓝牙：已关"
            // 已开 ⇒ ⚙ 已连台数（需 BLUETOOTH_CONNECT；没授权 ⇒ 只标"未授权"）
            val granted = Build.VERSION.SDK_INT < 31 ||
                c.checkSelfPermission("android.permission.BLUETOOTH_CONNECT") == PackageManager.PERMISSION_GRANTED
            if (!granted) return@runCatching "蓝牙：已开（连接信息：未授权）"
            val bm = runCatching { c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager }.getOrNull()
                ?: return@runCatching "蓝牙：已开"
            // 各 profile 的已连设备取并集（内部用 address 去重，✗ 不外给）
            val seen = HashSet<String>()
            for (p in intArrayOf(BluetoothProfile.GATT, BluetoothProfile.GATT_SERVER, BluetoothProfile.A2DP, BluetoothProfile.HEADSET)) {
                runCatching { bm.getConnectedDevices(p) }.getOrNull()?.forEach { d ->
                    runCatching { d.address }.getOrNull()?.let { seen += it }
                }
            }
            if (seen.isEmpty()) "蓝牙：已开" else "蓝牙：已开（已连 ${seen.size} 台）"
        }.getOrDefault("蓝牙：未知")
    }
}
