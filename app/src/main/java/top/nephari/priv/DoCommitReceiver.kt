package top.nephari.priv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.util.Log

/**
 * 管理员档 · 装卸的回执接收器（PackageInstaller 的 commit 结果回调）
 * —— 与探针 `doprobe` 的 `CommitReceiver` 同法（我们自己的那份）。
 */
class DoCommitReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        val pkg = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
        Log.i(DoReceiver.TAG, "COMMIT status=$status pkg=$pkg msg=$msg")
    }
}
