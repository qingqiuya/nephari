package top.nephari.priv.adb

import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import top.nephari.Prefs

/**
 * ★★ r177：**配对通知的两个回执入口**（都是本 App 自己的 PendingIntent 打过来的，exported=false）
 *
 *   · [ACTION_CODE_INPUT] —— 通知里那个 RemoteInput 输入框的提交（Shizuku 同法）
 *   · [ACTION_CANCEL]     —— 通知上的「取消」动作 ⇒ 撤通知 + 停服务
 *
 * ★ 剪贴板兜底**不走这里**：Android 10+ 后台（无焦点）读剪贴板被系统限制
 *   （`ClipboardManager.getPrimaryClip()` 返回 null）⇒ 那条动作直接拉起
 *   [ClipboardPairActivity]（透明、有焦点）去读，见该文件的注释。这里保留 [readClipboard]
 *   只为**自检如实观测**「广播态下读不读得到」，不当正路用。
 */
class AdbPairingReceiver : BroadcastReceiver() {

    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext
        Prefs.init(app)
        when (intent.action) {
            ACTION_CODE_INPUT -> {
                val code = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(AdbPairingService.KEY_CODE)?.toString().orEmpty()
                Log.i(TAG, "通知输入框提交：码长度=${code.trim().length}")   // ★ 不打码本身
                AdbPairingService.submit(app, code, "remote")
            }
            ACTION_CANCEL -> {
                Log.i(TAG, "通知「取消」⇒ 撤通知停服务")
                AdbPairingService.cancel(app)
            }
        }
    }

    companion object {
        const val TAG = "NephariPair"
        const val ACTION_CODE_INPUT = "top.nephari.pair.CODE_INPUT"
        const val ACTION_CANCEL = "top.nephari.pair.CANCEL_ACTION"

        /**
         * ★★ r179：**读剪贴板砍简**（作者 2026-09-27 02:18 口径）
         *   · **只读第一个 item**、`coerceToText` 转文本、`runCatching` 兜底（失败=null，不抛）
         *   · ✗ 砍掉「多 item 拼接」/「正则抽 6 位」/「后台重试」那一套 —— 口径改为：
         *     **用户点按钮那一下读一次 → trim 后必须「纯数字且正好 6 位」→ 否则直接丢弃并如实提示**
         *
         * ⚠️ 读取仍受 Android 10+ 限制：**无焦点进程读到 null** ⇒ 正路见 [ClipboardPairActivity]
         *   （透明 Activity 拿到焦点的**那一下**读一次）。
         */
        fun readClipboard(ctx: Context): String? = runCatching {
            val cm = ctx.getSystemService(android.content.ClipboardManager::class.java) ?: return null
            val clip = cm.primaryClip ?: return null
            if (clip.itemCount <= 0) return null
            // ★ 只取第一个 item（不拼接）；coerceToText 让 URI/Intent 之类也能转文本
            runCatching { clip.getItemAt(0).coerceToText(ctx)?.toString() }.getOrNull()
        }.getOrNull()

        /** 剪贴板的 item 个数（仅探针取证用；读取本身可能因无焦点为 0） */
        fun clipItemCount(ctx: Context): Int = runCatching {
            ctx.getSystemService(android.content.ClipboardManager::class.java)?.primaryClip?.itemCount ?: 0
        }.getOrDefault(0)

        /**
         * ★★ r179：**严格取码**（作者 02:18 口径）
         *   trim 后**必须**「纯数字且正好 6 位」，否则 ⇒ null（调用方**如实提示并丢弃**，不抽、不猜）。
         *   ✗ 不再去空白、不再从长文本里正则抽、不再多 item 拼接。
         */
        fun strictCode(s: String?): String? {
            val t = s?.trim() ?: return null
            return if (t.length == 6 && t.all { it.isDigit() }) t else null
        }
    }
}
