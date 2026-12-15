package top.nephari.priv.adb

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.Toast

/**
 * ★★ r177：**剪贴板兜底**（HyperOS/MIUI 通知输入不可用时的正路）
 * ★★ r179：**砍简**（作者 2026-09-27 02:18 口径）——
 *   只在用户点按钮（= 本 Activity 拿到焦点的）**那一下读一次**；
 *   trim 后**必须是「纯数字且正好 6 位」**，不符合 ⇒ **直接丢弃并如实提示**。
 *   ✗ 砍掉正则抽取 / 多 item 拼接 / 后台重试那一套。
 *
 * 为什么用「透明 Activity」而不是直接在广播里读：
 *   Android 10(API 29) 起 **后台读剪贴板被限制** —— 没有输入焦点的进程 `getPrimaryClip()` 返回 null。
 *   通知动作触发的是 **广播**（App 此时没焦点）⇒ 读不到。⇒ 起这个**透明、无标题、不进最近任务**的
 *   Activity 拿焦点，读一次，随后立刻 `finish()`。
 *
 * ★ 真机踩到的坑（r177）：**在 `onResume` 里读太早** —— 那一刻窗口还没拿到焦点。
 *   改成 **`onWindowFocusChanged(hasFocus=true)` 才读**（本版就在那一刻**读一次**，不重试）。
 */
class ClipboardPairActivity : Activity() {

    private var done = false

    /** ★ test-only：探针模式（只读 + 严格取码并留证，**不发起配对**）。正常入口恒为 false。 */
    private var probe = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        probe = intent?.getBooleanExtra(EXTRA_PROBE, false) ?: false
        // ★ 安全收尾：万一窗口一直拿不到焦点（熄屏 / 锁屏）⇒ 有界时间内**如实收摊**（这是兜底收尾，不是重试）
        window?.decorView?.postDelayed({
            if (!done) {
                done = true
                if (probe) {
                    writeProbe(null, null)
                } else {
                    Toast.makeText(this, "没拿到窗口焦点（可能熄屏/锁屏）⇒ 读不了剪贴板，如实收摊", Toast.LENGTH_LONG).show()
                    AdbPairingService.noteMiss(this, null)
                }
                finish()
            }
        }, FOCUS_WAIT_MS)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) readOnce()   // ★ 拿到焦点这一刻，**读一次**
    }

    /** ★ 就读一次：trim → 必须「纯数字 6 位」⇒ 交配对流程；否则**丢弃 + 如实提示** */
    private fun readOnce() {
        if (done) return
        done = true
        val raw = AdbPairingReceiver.readClipboard(this)
        val code = AdbPairingReceiver.strictCode(raw)
        if (probe) { writeProbe(raw, code); finish(); return }
        if (code == null) {
            Log.i(AdbPairingReceiver.TAG, "剪贴板兜底：读到「${raw?.trim()?.take(20)}」⇒ 不是纯 6 位数字 ⇒ 丢弃")
            Toast.makeText(
                this,
                if (raw.isNullOrBlank()) "剪贴板是空的 —— 先在「无线调试」面板上长按复制那 6 位码"
                else "剪贴板不是 6 位数字（读到「${raw.trim().take(16)}」）⇒ 已丢弃",
                Toast.LENGTH_LONG,
            ).show()
            AdbPairingService.noteMiss(this, raw)
            finish()
            return
        }
        Log.i(AdbPairingReceiver.TAG, "剪贴板兜底：读到 6 位数字 ⇒ 提交配对")
        AdbPairingService.submit(this, code, "clipboard", raw)
        finish()
    }

    /** ★ test-only：把「读到的原文 + 取到的码」落到 `files/last-clip.json` 供 adb 取证。 */
    private fun writeProbe(raw: String?, code: String?) {
        runCatching {
            val obj = org.json.JSONObject()
            obj.put("raw", raw ?: org.json.JSONObject.NULL)
            obj.put("itemCount", AdbPairingReceiver.clipItemCount(this))
            obj.put("code", code ?: org.json.JSONObject.NULL)
            obj.put("probe", true)
            java.io.File(filesDir, "last-clip.json").writeText(obj.toString())
        }.onFailure { Log.w(AdbPairingReceiver.TAG, "写 last-clip.json 失败：$it") }
    }

    companion object {
        /** ★ test-only：adb 自检钩子用；正常入口不传此 extra。 */
        const val EXTRA_PROBE = "probe"
        /** 等窗口焦点的上限（超时即如实收摊，**不是**重试） */
        private const val FOCUS_WAIT_MS = 1500L
    }
}
