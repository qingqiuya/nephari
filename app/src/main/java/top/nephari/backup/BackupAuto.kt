package top.nephari.backup

import android.content.Context
import android.util.Log
import top.nephari.Prefs

/**
 * ★★ beta 0.3.x：**自动备份 + 远端副本**（2026-11-27）
 *
 * 为什么单独一个文件：自动备份原来只有开关和 `Prefs.backupDue()`，**真正跑起来的那段只写在
 * `priv/BackupTest`（自检钩子）里** ⇒ 换句话说「开关是摆设，App 自己从不备份」。这轮把它挪到主代码，
 * 由 `MainActivity` 启动时调一次（幂等），并顺手接上 WebDAV 副本 —— 顺序固定：
 *
 *   ① 本地出包（`BackupManager.exportNative`，走既有加密/轮转逻辑）→ 失败就到此为止
 *   ② 本机成功 且 配了 WebDAV 且开着自动上传 → 读回**同一份字节** PUT 上去 → 远端轮转
 *
 * 纪律：
 *  · 远端失败**只报告**，本地那份已经在盘上了，绝不因为远端挂掉就说「备份失败」
 *  · 没口令就不跑（含 key 的包必须有口令），如实记日志，✗ 不产出无口令的加密包
 *  · 全程后台线程；本文件不打印任何口令/URL 里的凭据
 */
object BackupAuto {

    private const val TAG = "NephosBackup"

    data class Result(
        val ran: Boolean,
        val file: String = "",
        val bytes: Long = 0,
        val localOk: Boolean = false,
        /** 远端那句话（没配 WebDAV 就是空） */
        val remote: String = "",
        val msg: String = "",
    ) {
        fun describe(): String = buildString {
            if (!ran) append(msg.ifBlank { "没到点，没跑" })
            else {
                append(if (localOk) "本地 ✓ $file（${Webdav.human(bytes)}）" else "本地 ✗ $msg")
                if (remote.isNotBlank()) append("｜远端：$remote")
            }
        }
    }

    /**
     * 到点就备份（App 启动时调；幂等）。@return 有没有真跑、跑了什么结果
     */
    fun runIfDue(ctx: Context): Result {
        if (!Prefs.backupDue()) return Result(false, msg = "没到点（下次到点：${nextDueText()}）")
        val pass = Prefs.backupAutoPass
        if (pass.isBlank()) {
            Log.w(TAG, "自动备份到点但没口令 ⇒ 跳过（如实，不假装成功）")
            return Result(false, msg = "到点但没设自动备份口令 ⇒ 跳过")
        }
        return exportAndUpload(ctx, Prefs.backupOptions(), pass, tag = "auto", rotateLocal = true)
    }

    /**
     * 出一份包；`upload=true` 时把**同一份字节**再传一份到 WebDAV。
     * @param tag 文件名里的标记（`auto` / `manual` / `pre-restore` …）
     */
    fun exportAndUpload(
        ctx: Context,
        opts: BackupManager.Options,
        pass: String,
        tag: String,
        rotateLocal: Boolean = true,
        forceUpload: Boolean = false,
    ): Result {
        val r = BackupManager.exportNative(ctx, opts, pass, tag)
        if (!r.ok) {
            Log.e(TAG, "本地出包失败：${r.error}")
            return Result(true, localOk = false, msg = r.error)
        }
        if (rotateLocal) BackupManager.rotate(ctx, Prefs.backupKeep)
        Prefs.backupLastAt = System.currentTimeMillis()
        Log.i(TAG, "本地出包 ✓ ${r.file} ${r.bytes}B")

        val wantRemote = Prefs.webdavUrl.isNotBlank() && (forceUpload || Prefs.webdavAuto)
        if (!wantRemote) return Result(true, r.file, r.bytes, localOk = true)

        val bytes = BackupManager.readSnapshot(ctx, r.file)
        if (bytes == null) {
            Log.w(TAG, "本地成功但读不回产物（${r.file}）⇒ 远端跳过")
            return Result(true, r.file, r.bytes, localOk = true, remote = "跳过：读不回本地产物")
        }
        val cfg = Webdav.Cfg(Prefs.webdavUrl, Prefs.webdavUser, Prefs.webdavPass)
        val up = Webdav.upload(cfg, r.file, bytes)
        if (!up.ok) {
            Log.w(TAG, "远端上传失败：${up.msg}")
            return Result(true, r.file, r.bytes, localOk = true, remote = "✗ ${up.msg}")
        }
        Prefs.webdavLastAt = System.currentTimeMillis()
        val (po, _) = Webdav.prune(cfg, Prefs.webdavKeep)
        Log.i(TAG, "远端上传 ✓ ${r.file}｜${po.msg}")
        return Result(true, r.file, r.bytes, localOk = true, remote = "✓ ${up.msg}" + (if (po.ok) "｜${po.msg}" else "｜轮转：${po.msg}"))
    }

    /** 「下次到点」的人话（没开自动备份就说没开） */
    fun nextDueText(): String {
        if (!Prefs.backupAuto) return "自动备份是关的"
        val at = Prefs.backupLastAt
        if (at <= 0) return "立即"
        val next = at + Prefs.backupIntervalDays * 86_400_000L
        val left = next - System.currentTimeMillis()
        if (left <= 0) return "已到点"
        val h = left / 3_600_000L
        return if (h >= 24) "${h / 24} 天 ${h % 24} 小时后" else "${h} 小时后"
    }
}
