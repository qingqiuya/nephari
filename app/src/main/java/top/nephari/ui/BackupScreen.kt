package top.nephari.ui

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.ui.NephAlertDialog as AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.nephari.Prefs
import top.nephari.backup.BackupAuto
import top.nephari.backup.BackupManager
import top.nephari.backup.Webdav
import top.nephari.backup.ImporterRegistry
import top.nephari.backup.ImportMode
import top.nephari.backup.NephariImporter
import top.nephari.backup.RikkaImporter
import top.nephari.backup.RikkaExport
import top.nephari.data.PersonaStore
import top.nephari.security.SecretStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ★★ r204（乙-13）：设置 → 备份与还原
 *
 * 结构（照设计 §5）：
 *   立即备份 · 从备份还原 · 快照列表（时间/大小）
 *   自动备份：开关 · 频率 · 保留份数 · 目标目录
 *   备份内容：☑设置 ☑人格 ☑记忆 ☑会话 ☐工作区文件 ☑key（选了 key ⇒ 要求设口令）
 *   兼容：导出酒馆卡（PNG/JSON）· 导入酒馆卡
 *
 * ★ 零特殊权限（App 目录 / SAF）；✗ 不建系统定时任务（自动备份是 App 内开关）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupPageScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    var tick by remember { mutableStateOf(0) }
    fun refresh() { tick++ }
    var msg by remember { mutableStateOf("") }
    // ★★ r294 修（导入闪退根因 · 0.8.56-importfix）：say() 会被**后台线程**调用（导入/导出/恢复都在 Thread 里跑）——
    //   在非 Looper 线程直接 `Toast.makeText(...).show()` ⇒ `NullPointerException: Can't toast on a thread
    //   that has not called Looper.prepare()` ⇒ 未捕获 ⇒ 进程被杀（作者看到的就是「闪退」）。
    //   （r285/r286 只走测试钩子，UI 这条 importZip 路从没被点过 ⇒ 一直没暴露）
    //   ⇒ 统一**抛到主线程**再更新状态 + 弹 Toast；主线程直呼时保持同步（行为不变）。
    fun say(s: String) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            msg = s; Toast.makeText(ctx, s, Toast.LENGTH_LONG).show()
        } else {
            mainHandler.post { msg = s; Toast.makeText(ctx, s, Toast.LENGTH_LONG).show() }
        }
    }

    // 内容开关（persist 到 Prefs）
    var opts by remember(tick) { mutableStateOf(Prefs.backupOptions()) }
    fun saveOpts(o: BackupManager.Options) { opts = o; Prefs.setBackupOptions(o) }

    // 口令弹窗：action = "export" | "export-as" | "restore-full" | "restore-merge" | "auto"
    var passDialog by remember { mutableStateOf<String?>(null) }
    var pendingRestore by remember { mutableStateOf<ByteArray?>(null) }
    var pendingPreview by remember { mutableStateOf<BackupManager.Plan?>(null) }
    var pendingSaveUri by remember { mutableStateOf<Uri?>(null) }
    var passInput by remember { mutableStateOf("") }

    // ★★ 乙-16（r207）：导入外部包（选中 ⇒ 分析 ⇒ 弹「将要导入什么」⇒ 真导）
    var rikkaPending by remember { mutableStateOf<Pair<java.io.File, RikkaImporter.Analysis>?>(null) }
    var rikkaReport by remember { mutableStateOf<org.json.JSONObject?>(null) }
    var rikkaBusy by remember { mutableStateOf(false) }
    // ★★ r285：★ 默认**合并**（✗ 不覆盖现有数据）；**覆盖**需二次确认且默认关
    var rikkaMode by remember { mutableStateOf(ImportMode.MERGE) }
    var rikkaConfirmOverwrite by remember { mutableStateOf(false) }
    // ★★ r285：真导入（后台线程）：先存「导入前快照」⇒ 中间格式 ⇒ 落库
    fun startRikkaImport(f: java.io.File, a: RikkaImporter.Analysis, mode: ImportMode) {
        rikkaBusy = true; say("正在导入（先存「导入前快照」，中间格式，落库 ＋ 拷附件）…")
        Thread {
            try {
                val r = RikkaImporter.runImport(ctx, f, a, mode)
                rikkaReport = RikkaImporter.reportJson(r)
                say(r.describe)
            } catch (e: Throwable) {
                say("导入失败：${e.message ?: e.javaClass.simpleName}")
            } finally { rikkaBusy = false; rikkaPending = null; refresh() }
        }.start()
    }
    // ★★ r285（口径更正 22:47 · 作者）：**一个入口，自动识别包类型** ——
    //   ① 我们的备份（zip 里有 data.json）⇒ 走「恢复」（全量/合并）
    //   ② 外部备份（settings.json + rikka_hub.db）⇒ 走「导入」（五样）
    //   ③ 都不是 ⇒ **如实拒绝**（✗ 不瞎试、不静默）
    val pickAny = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) { say("没选包（已取消）"); return@rememberLauncherForActivityResult }
        runCatching {
            ctx.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        rikkaBusy = true; say("正在识别包类型…")
        Thread {
            try {
                // ★ 只**列 zip 条目**判型（✗ 不把 167M 整包读进内存）
                val f = RikkaImporter.stage(ctx, uri)
                if (f == null) { say("读不到这个文件"); return@Thread }
                // ★★ r292：**注册表选路**（以后加 Cherry Studio / Chatbox / 酒馆卡 只加一个类 —— ✗ 不用动这里）
                val imp = ImporterRegistry.find(f)
                when (imp?.id) {
                    NephariImporter.id -> {
                        val bytes = runCatching { f.readBytes() }.getOrNull()
                        val plan = bytes?.let { BackupManager.preview(ctx, it) }
                        if (bytes != null && plan != null && plan.ok) {
                            pendingRestore = bytes; pendingPreview = plan   // ⇒ 恢复（弹「将要恢复什么」）
                        } else {
                            say("像是 Nephari 备份，但读不了：${plan?.error ?: "读取失败"}")
                        }
                    }
                    RikkaImporter.id -> {
                        rikkaPending = f to RikkaImporter.analyze(ctx, f)      // ⇒ 导入（弹「将要导入什么」）
                    }
                    else -> say("认不出这个包：既不是 Nephari 备份（缺 data.json），也不是 RikkaHub 备份（缺 settings.json / rikka_hub.db）")
                }
            } catch (e: Throwable) {
                say("识别失败：${e.message ?: e.javaClass.simpleName}")
            } finally { rikkaBusy = false }
        }.start()
    }
    // ★★ r209（乙-18）："另存为…" 走 **ACTION_CREATE_DOCUMENT**（真机选目录/文件名落包）
    val pickSaveAs = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        if (opts.keys && Prefs.backupAutoPass.isBlank()) { pendingSaveUri = uri; passDialog = "export-as" }
        else doExportToUri(ctx, uri, opts, Prefs.backupAutoPass.ifBlank { "" }, ::say, ::refresh)
    }
    // 选 SAF 目录
    val pickDir = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            ctx.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        Prefs.backupDirUri = uri.toString(); say("目标目录已设为 SAF：$uri"); refresh()
    }
    // 选卡文件（导入）
    var importCardMode by remember { mutableStateOf(false) }
    val pickCard = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val bytes = BackupManager.readBytes(ctx, uri)
        if (bytes == null) { say("读不到这个文件"); return@rememberLauncherForActivityResult }
        val r = BackupManager.importCard(ctx, bytes, uri.lastPathSegment ?: "card")
        say(if (r.ok) "导入卡${r.selfCheck}" else "${r.error}"); refresh()
    }

    // ★★ 乙-17（r208）：导出外部备份包（★★ 明文护栏：强确认 / 默认不带 key / -plain / 用完删）
    var expDialog by remember { mutableStateOf(false) }
    var expKeys by remember { mutableStateOf(false) }
    var expBusy by remember { mutableStateOf(false) }
    var expReport by remember { mutableStateOf<org.json.JSONObject?>(null) }

    // ★★ beta 0.3.x（2026-11-27）：本地快照 / 自动备份 / WebDAV 副本
    var autoOn by remember(tick) { mutableStateOf(Prefs.backupAuto) }
    var keepN by remember(tick) { mutableIntStateOf(Prefs.backupKeep) }
    var intervalDays by remember(tick) { mutableIntStateOf(Prefs.backupIntervalDays) }
    var wdUrl by remember(tick) { mutableStateOf(Prefs.webdavUrl) }
    var wdUser by remember(tick) { mutableStateOf(Prefs.webdavUser) }
    var wdPass by remember(tick) { mutableStateOf(Prefs.webdavPass) }
    var wdAuto by remember(tick) { mutableStateOf(Prefs.webdavAuto) }
    var wdKeep by remember(tick) { mutableIntStateOf(Prefs.webdavKeep) }
    var remote by remember { mutableStateOf<List<Webdav.Remote>?>(null) }
    // ★ Toast 会消失，所以把「最近一次 WebDAV 动作的结果」也留在卡片里
    var wdMsg by remember { mutableStateOf("") }
    var wdBusy by remember { mutableStateOf(false) }

    // （r285：原「选外部包」独立入口已并入 pickAny 自动识别）

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            NephTopBar(title = "备份与还原", onBack = onBack)
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(Neph.spacing.space4).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            if (msg.isNotBlank()) Text(msg, style = Neph.type.caption, color = Neph.colors.primary)
            Text("目标：${BackupManager.targetLabel(ctx)}", style = Neph.type.label, color = Neph.colors.muted)

            // ---------------- 立即备份 ----------------
            SectionCard("立即备份") {
                Text("内容：" + opts.summary(), style = Neph.type.body)
                // ★★ r292（B4）：**包含项预设**（轻量 / 全量两张清单）
                // 长预设文案各占一行，不在窄屏/大字体下强制等分宽度。
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    BigBtn("轻量：设置/人格/记忆", Modifier.fillMaxWidth()) {
                        saveOpts(BackupManager.presetLight()); say("已切「轻量」：设置/人格/记忆")
                    }
                    BigBtn("全量：+会话+工作区+档案", Modifier.fillMaxWidth()) {
                        saveOpts(BackupManager.presetFull()); say("已切「全量」：＋会话 ＋工作区文件 ＋用户档案 ＋key")
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    BigBtn("立即备份", Modifier.weight(1f)) {
                        if (opts.keys && Prefs.backupAutoPass.isBlank()) {
                            passDialog = "export"
                        } else {
                            doExport(ctx, opts, Prefs.backupAutoPass.ifBlank { "" }, ::say, ::refresh)
                        }
                    }
                }
                BigBtn("另存为…（SAF：真机选目录/文件名）", Modifier.fillMaxWidth()) {
                    pickSaveAs.launch("nephari-backup-${System.currentTimeMillis()}.zip")
                }
            }

            // ---------------- ★★ beta 0.3.x：本地快照 + 自动备份（★ 主路径，WebDAV 只是副本） ----------------
            SectionCard("本地快照 · 自动备份") {
                val snaps = remember(tick) { BackupManager.listSnapshots(ctx) }
                Text(
                    "本地是主：备份先落在本机（${BackupManager.targetLabel(ctx)}），WebDAV 只是副本。\n" +
                        "自动备份＝App 打开时判一次「到点没」（1~30 天），出包后按「保留份数」轮转。",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
                SettingsToggleRow("自动备份", autoOn, { autoOn = it; Prefs.backupAuto = it; refresh() },
                    description = if (Prefs.backupAutoPass.isBlank()) "未设置加密口令，暂不执行自动备份" else null)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2), verticalAlignment = Alignment.CenterVertically) {
                    Text("间隔 ${intervalDays} 天", style = Neph.type.body, modifier = Modifier.weight(1f))
                    BigBtn("-", Modifier.width(48.dp), a11yLabel = "减少备份间隔天数") { intervalDays = (intervalDays - 1).coerceIn(1, 30); Prefs.backupIntervalDays = intervalDays }
                    BigBtn("+", Modifier.width(48.dp), a11yLabel = "增加备份间隔天数") { intervalDays = (intervalDays + 1).coerceIn(1, 30); Prefs.backupIntervalDays = intervalDays }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2), verticalAlignment = Alignment.CenterVertically) {
                    Text("本地留 ${keepN} 份", style = Neph.type.body, modifier = Modifier.weight(1f))
                    BigBtn("-", Modifier.width(48.dp), a11yLabel = "减少本地保留份数") { keepN = (keepN - 1).coerceIn(0, 100); Prefs.backupKeep = keepN }
                    BigBtn("+", Modifier.width(48.dp), a11yLabel = "增加本地保留份数") { keepN = (keepN + 1).coerceIn(0, 100); Prefs.backupKeep = keepN }
                }
                Text("下次到点：${BackupAuto.nextDueText()}｜口令：" + (if (Prefs.backupAutoPass.isBlank()) "未设" else "已设（保险柜）"), style = Neph.type.label, color = Neph.colors.muted)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    BigBtn("设自动备份口令", Modifier.weight(1f)) { passDialog = "auto" }
                    BigBtn("立即备份 + 传副本", Modifier.weight(1f)) {
                        val pass = Prefs.backupAutoPass
                        if (opts.keys && pass.isBlank()) passDialog = "export-upload"
                        else {
                            say("正在出包…")
                            Thread {
                                val r = BackupAuto.exportAndUpload(ctx, opts, pass, "manual", forceUpload = true)
                                say(r.describe()); refresh()
                            }.start()
                        }
                    }
                }
                Text("本机 ${snaps.size} 份快照：", style = Neph.type.bodyStrong)
                if (snaps.isEmpty()) Text("（还没有 —— 点上面「立即备份」或等自动备份到点）", style = Neph.type.label, color = Neph.colors.muted)
                snaps.take(12).forEach { sn ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "${fmtAt(sn.at)} · ${human(sn.bytes)}" + (if (sn.local) "" else " · SAF"),
                            style = Neph.type.label, color = Neph.colors.muted, modifier = Modifier.weight(1f),
                        )
                        BigBtn("恢复", Modifier.width(60.dp)) {
                            val b = BackupManager.readSnapshot(ctx, sn.name)
                            val p = b?.let { BackupManager.preview(ctx, it) }
                            if (b == null || p == null) say("读不出 ${sn.name}") else { pendingRestore = b; pendingPreview = p }
                        }
                        Spacer(Modifier.width(Neph.spacing.space1))
                        BigBtn("删", Modifier.width(44.dp)) {
                            if (BackupManager.deleteSnapshot(ctx, sn.name)) { say("已删 ${sn.name}"); refresh() } else say("仅本机目录里的能删")
                        }
                    }
                }
            }

            // ---------------- ★★ beta 0.3.x：WebDAV 副本（可选出口） ----------------
            SectionCard("WebDAV 副本（可选 · 自家 NAS / Nextcloud）") {
                Text(
                    "填一个 WebDAV 目录地址（例 https://dav.example.com/backup）。\n" +
                        "仅支持 WebDAV 协议。口令存储在系统保险柜中，不随备份导出。",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
                OutlinedTextField(value = wdUrl, onValueChange = { wdUrl = it }, label = { Text("WebDAV 目录 URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    OutlinedTextField(value = wdUser, onValueChange = { wdUser = it }, label = { Text("用户名") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(
                        value = wdPass, onValueChange = { wdPass = it }, label = { Text("WebDAV 口令") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.weight(1f),
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    BigBtn("保存", Modifier.weight(1f)) {
                        Prefs.webdavUrl = wdUrl; Prefs.webdavUser = wdUser; Prefs.webdavPass = wdPass
                        say("已保存（口令入保险柜）"); refresh()
                    }
                    BigBtn("测试连接", Modifier.weight(1f)) {
                        if (wdBusy) return@BigBtn
                        Prefs.webdavUrl = wdUrl; Prefs.webdavUser = wdUser; Prefs.webdavPass = wdPass
                        wdBusy = true; wdMsg = "测试中…"
                        Thread {
                            val o = Webdav.test(Webdav.Cfg(wdUrl, wdUser, wdPass))
                            wdMsg = (if (o.ok) "" else "") + o.msg; say(wdMsg); wdBusy = false; refresh()
                        }.start()
                    }
                }
                SettingsToggleRow("自动上传副本", wdAuto, { wdAuto = it; Prefs.webdavAuto = it; refresh() })
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("远端留 $wdKeep 份", style = Neph.type.label, color = Neph.colors.muted, modifier = Modifier.weight(1f))
                    BigBtn("-", Modifier.width(48.dp), a11yLabel = "减少远端保留份数") { wdKeep = (wdKeep - 1).coerceIn(0, 100); Prefs.webdavKeep = wdKeep }
                    Spacer(Modifier.width(Neph.spacing.space1))
                    BigBtn("+", Modifier.width(48.dp), a11yLabel = "增加远端保留份数") { wdKeep = (wdKeep + 1).coerceIn(0, 100); Prefs.webdavKeep = wdKeep }
                }
                Text(
                    "状态：" + Prefs.webdavLine(),
                    style = Neph.type.label, color = Neph.colors.muted,
                )
                if (wdMsg.isNotBlank()) Text(wdMsg, style = Neph.type.label, color = Neph.colors.primary)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    BigBtn(if (wdBusy) "列目录中…" else "刷新远端列表", Modifier.weight(1f)) {
                        if (wdBusy) return@BigBtn
                        wdBusy = true; wdMsg = "读取远端…"
                        Thread {
                            val (o, l) = Webdav.list(Webdav.Cfg(Prefs.webdavUrl, Prefs.webdavUser, Prefs.webdavPass))
                            remote = l.filter { it.name.startsWith("nephari-") && it.name.endsWith(".zip") }
                            wdMsg = (if (o.ok) "" else "") + o.msg + "（备份 ${remote?.size ?: 0} 份）"
                            say(wdMsg); wdBusy = false; refresh()
                        }.start()
                    }
                    BigBtn("立即上传", Modifier.weight(1f)) {
                        val pass = Prefs.backupAutoPass
                        if (opts.keys && pass.isBlank()) passDialog = "export-upload"
                        else {
                            wdMsg = "正在出包并上传…"; say(wdMsg)
                            Thread {
                                val r = BackupAuto.exportAndUpload(ctx, opts, pass, "manual", forceUpload = true)
                                wdMsg = r.describe(); say(wdMsg); refresh()
                            }.start()
                        }
                    }
                }
                remote?.forEach { r ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("${r.name} · ${human(r.size)}", style = Neph.type.label, color = Neph.colors.muted, modifier = Modifier.weight(1f))
                        BigBtn("下载还原", Modifier.width(88.dp)) {
                            if (wdBusy) return@BigBtn
                            wdBusy = true; say("下载中…")
                            Thread {
                                val (o, b) = Webdav.download(Webdav.Cfg(Prefs.webdavUrl, Prefs.webdavUser, Prefs.webdavPass), r.name)
                                val p = b?.let { BackupManager.preview(ctx, it) }
                                if (b == null || p == null) say("${o.msg}") else { pendingRestore = b; pendingPreview = p; say("已下载 ${r.name}，请确认恢复方式") }
                                wdBusy = false; refresh()
                            }.start()
                        }
                        Spacer(Modifier.width(Neph.spacing.space1))
                        BigBtn("删", Modifier.width(44.dp)) {
                            Thread {
                                val o = Webdav.delete(Webdav.Cfg(Prefs.webdavUrl, Prefs.webdavUser, Prefs.webdavPass), r.name)
                                say((if (o.ok) "" else "") + o.msg); remote = remote?.filter { it.name != r.name }; refresh()
                            }.start()
                        }
                    }
                }
            }

            // ---------------- ★★ r286：导入备份（★ 一个入口 · 选包自动识别：恢复 / 导入）----------------
            SectionCard("导入备份") {
                Text("选择备份包后将自动识别类型并导入。", style = Neph.type.body)
                Text("恢复：将导出的备份包还原至本机，支持全量覆盖或仅合并人格与记忆。", style = Neph.type.body, color = Neph.colors.primary)
                Text(
                    "支持识别以下两类备份包：\n" +
                        "① 本应用备份（zip 格式，内含 data.json）：支持全量覆盖现值或仅合并追加人格与记忆。\n" +
                        "② RikkaHub 备份（含 settings.json 与数据库）：导入人格、记忆、历史会话、附件与技能。\n" +
                        "若格式不符则拒绝导入；执行前均会自动保存快照，以便随时回滚。",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
                BigBtn(if (rikkaBusy) "识别中…" else "选择包（自动识别）…", Modifier.fillMaxWidth()) {
                    if (!rikkaBusy) pickAny.launch(arrayOf("*/*"))
                }
                // ★ 空状态：一句实话，✗ 别让人点了个寂寞
                val snapsRestore = remember(tick) { BackupManager.listSnapshots(ctx) }
                if (snapsRestore.isEmpty())
                    Text("（目前一份备份都没有 —— 先在上面「立即备份」出一份，或直接选一份别处的包 / 一份 RikkaHub 的包）", style = Neph.type.label, color = Neph.colors.muted)
                else
                    Text("（本机有 ${snapsRestore.size} 份快照 —— 也可直接点下面的「快照列表」恢复）", style = Neph.type.label, color = Neph.colors.muted)
            }

            // ---------------- ★★ 乙-17（r208）：导出外部备份包（反方向 · ★★ 明文护栏） ----------------
            SectionCard("导出 RikkaHub 同构包（明文 · 迁移用）") {
                Text(
                    "将本应用数据导出为 RikkaHub 兼容格式（含 settings.json、数据库、附件与技能）。\n" +
                        "⚠️ 明文不加密，文件名带 -plain；默认不带 key（要带需再勾一次 ＋ 强确认）；\n" +
                        "导出后请尽快删除（里面是全部会话/记忆/附件）。",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
                Spacer(Modifier.width(Neph.spacing.space2))
                BigBtn("导出同构包（明文）…", Modifier.fillMaxWidth()) { expKeys = false; expDialog = true }
            }

            // ---------------- 兼容：酒馆卡 ----------------
            SectionCard("兼容 · 酒馆角色卡（PNG tEXt / JSON spec）") {
                val personas = remember(tick) { PersonaStore.list() }
                Text("导出人格 → 酒馆卡（给 RikkaHub / SillyTavern 用）", style = Neph.type.body)
                personas.forEach { p ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("#${p.id} ${p.name}", style = Neph.type.body, modifier = Modifier.weight(1f))
                        BigBtn("PNG", Modifier.width(72.dp)) {
                            val r = BackupManager.exportCard(ctx, p.id, true); say(if (r.ok) "PNG 卡${r.selfCheck}" else "${r.error}"); refresh()
                        }
                        Spacer(Modifier.width(Neph.spacing.space2))
                        BigBtn("JSON", Modifier.width(72.dp)) {
                            val r = BackupManager.exportCard(ctx, p.id, false); say(if (r.ok) "JSON 卡${r.selfCheck}" else "${r.error}"); refresh()
                        }
                    }
                }
                BigBtn("导入酒馆卡（PNG / JSON）…", Modifier.fillMaxWidth()) { importCardMode = true; pickCard.launch(arrayOf("image/png", "application/json")) }
            }
        }
    }

    // ---------------- 弹窗：口令 ----------------
    if (passDialog != null) {
        val mode = passDialog!!
        AlertDialog(
            onDismissRequest = { passDialog = null },
            title = { Text(if (mode == "auto") "设置自动备份口令" else "口令加密") },
            text = {
                Column {
                    Text(
                        when (mode) {
                            "auto" -> "自动备份需设置口令（仅保存在本机密钥库，不存明文）"
                            "export-upload" -> "导出包含 Key 的备份并上传至 WebDAV 时，须先设置加密口令"
                            else -> "含 key 的备份必须口令加密（PBKDF2 + AES-256-GCM）。口令不入包，忘了就解不开。"
                        }, style = Neph.type.body,
                    )
                    OutlinedTextField(
                        value = passInput, onValueChange = { passInput = it },
                        label = { Text("口令") }, visualTransformation = PasswordVisualTransformation(),
                        singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = Neph.spacing.space2),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val pass = passInput; passInput = ""; val m = mode; passDialog = null
                    when (m) {
                        "auto" -> { Prefs.backupAutoPass = pass; say(if (pass.isBlank()) "已清空自动备份口令" else "已设自动备份口令（存保险柜）"); refresh() }
                        "export" -> doExport(ctx, opts, pass, ::say, ::refresh)
                        "export-upload" -> Thread {
                            val r = BackupAuto.exportAndUpload(ctx, opts, pass, "manual", forceUpload = true)
                            say(r.describe()); refresh()
                        }.start()
                        "export-as" -> { val u = pendingSaveUri; pendingSaveUri = null; if (u != null) doExportToUri(ctx, u, opts, pass, ::say, ::refresh) }
                    }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { passInput = ""; passDialog = null }) { Text("取消") } },
        )
    }

    // ---------------- 弹窗：还原前「将要恢复什么」 ----------------
    val plan = pendingPreview
    val bytes = pendingRestore
    if (plan != null && bytes != null) {
        AlertDialog(
            onDismissRequest = { pendingPreview = null; pendingRestore = null },
            title = { Text("将要恢复什么") },
            text = {
                Column {
                    Text(plan.describe(), style = Neph.type.body)
                    Text("\n两种模式：", style = Neph.type.bodyStrong)
                    Text("· 全量还原：覆盖现值（先自动存「还原前快照」）", style = Neph.type.body)
                    Text("· 合并追加：只把备份里的人格/记忆加进来", style = Neph.type.body)
                    if (plan.needsPass) {
                        OutlinedTextField(
                            value = passInput, onValueChange = { passInput = it },
                            label = { Text("口令（包里含 key）") }, visualTransformation = PasswordVisualTransformation(),
                            singleLine = true, modifier = Modifier.fillMaxWidth().padding(top = Neph.spacing.space2),
                        )
                    }
                }
            },
            confirmButton = {
                Row {
                    TextButton(onClick = {
                        val p = passInput; passInput = ""; pendingPreview = null; pendingRestore = null
                        runRestore(ctx, bytes, BackupManager.Mode.FULL, p, ::say, ::refresh)
                    }) { Text("全量还原") }
                    TextButton(onClick = {
                        val p = passInput; passInput = ""; pendingPreview = null; pendingRestore = null
                        runRestore(ctx, bytes, BackupManager.Mode.MERGE, p, ::say, ::refresh)
                    }) { Text("合并追加") }
                }
            },
            dismissButton = { TextButton(onClick = { pendingPreview = null; pendingRestore = null; passInput = "" }) { Text("取消") } },
        )
    }
    // ---------------- 弹窗：外部包导入预览（★ 先给人看「将要导入什么」） ----------------
    rikkaPending?.let { (f, a) ->
        AlertDialog(
            onDismissRequest = { if (!rikkaBusy) rikkaPending = null },
            title = { Text("将要导入什么") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(a.describe, style = Neph.type.body)
                    if (a.facts.optInt("引用但包内没有") > 0) {
                        Text(
                            "\n注意：有 ${a.facts.optInt("引用但包内没有")} 个附件在原备份包里就不存在，这部分无法导入。",
                            style = Neph.type.caption, color = Neph.colors.danger,
                        )
                    }
                    // ★★ r285：导入模式（★ 默认合并；覆盖默认关 ＋ 二次确认）
                    Text("\n导入模式：", style = Neph.type.bodyStrong)
                    Text("· 合并（默认）：仅添加包内数据，不影响现有数据", style = Neph.type.body)
                    CheckRow("覆盖现有数据（默认关：会先清空现有人格/记忆/会话）", rikkaMode == ImportMode.OVERWRITE) {
                        rikkaMode = if (it) ImportMode.OVERWRITE else ImportMode.MERGE
                    }
                    Text("导入前将自动保存快照", style = Neph.type.label, color = Neph.colors.muted)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (rikkaMode == ImportMode.OVERWRITE) rikkaConfirmOverwrite = true
                    else startRikkaImport(f, a, ImportMode.MERGE)
                }) { Text(if (rikkaBusy) "导入中…" else "开始导入") }
            },
            dismissButton = { TextButton(onClick = { rikkaPending = null }) { Text("取消") } },
        )
    }

    // ---------------- 弹窗：外部包导入结果（★ 只给结论，✗ 不摆调试指标） ----------------
    rikkaReport?.let { rep ->
        val ok = rep.optBoolean("ok", true)
        val landed = rep.optJSONObject("landed") ?: org.json.JSONObject()
        val source = rep.optJSONObject("source") ?: org.json.JSONObject()
        val snapshot = rep.optString("snapshot")
        AlertDialog(
            onDismissRequest = { rikkaReport = null },
            title = { Text(if (ok) "导入完成" else "导入未完成") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (!ok) {
                        Text(
                            rep.optString("error").ifBlank { "导入过程中出现异常，数据未被改动。" },
                            style = Neph.type.body, color = Neph.colors.danger,
                        )
                    } else {
                        Text(
                            "导入成功：共恢复 ${landed.optInt("会话")} 条会话（${landed.optInt("消息")} 条消息）、" +
                                "${landed.optInt("记忆")} 条记忆，人格 ${landed.optInt("人格")} 个。",
                            style = Neph.type.bodyStrong,
                        )
                        // 附件：只报「落地了几个」；源包里本来就缺的如实说一句，✗ 不甩开发口径
                        val landedAtt = landed.optInt("附件(文件)")
                        val sourceAtt = source.optInt("附件(managed_files)", -1)
                        Text(
                            if (sourceAtt > landedAtt)
                                "附件：已恢复 $landedAtt 个；原备份包内另有 ${sourceAtt - landedAtt} 个附件本体缺失，无法恢复。"
                            else
                                "附件：已恢复 $landedAtt 个，完整。",
                            style = Neph.type.body,
                        )
                        val conn = landed.optInt("模型连接")
                        val keys = landed.optInt("key(进保险柜)")
                        if (conn > 0 || keys > 0) {
                            Text(
                                "模型连接 $conn 个" + if (keys > 0) "，密钥 $keys 把已存入本机保险柜" else "",
                                style = Neph.type.body,
                            )
                        }
                    }
                    if (snapshot.isNotBlank()) {
                        Text(
                            "\n如需回滚：到上方快照列表恢复「$snapshot」。",
                            style = Neph.type.label, color = Neph.colors.muted,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { rikkaReport = null; refresh() }) { Text("知道了") }
            },
        )
    }
    // ---------------- 弹窗：导出同构包（★★ 明文护栏：强确认 · 默认不带 key） ----------------
    if (expDialog) {
        AlertDialog(
            onDismissRequest = { if (!expBusy) expDialog = false },
            title = { Text("⚠️ 导出【明文】同构包") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("以 RikkaHub 兼容格式导出（明文不加密）。", style = Neph.type.body)
                    Text("· 文件名包含 -plain 标记", style = Neph.type.body)
                    Text("· 默认不带密钥（勾选后可包含）", style = Neph.type.body)
                    Text("· 导出后请妥善保管或尽快删除", style = Neph.type.body)
                    Spacer(Modifier.width(Neph.spacing.space1))
                    CheckRow("同时带上密钥（明文写进包！）", expKeys) { expKeys = it }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    expBusy = true; say("正在导出同构包…")
                    Thread {
                        try {
                            val rep = RikkaExport.export(ctx, includeKeys = expKeys, confirmed = true)
                            expReport = RikkaExport.reportJson(rep)
                            say(if (rep.ok) "已导出 ${rep.file}" else "${rep.error}")
                        } catch (e: Throwable) {
                            say("导出失败：${e.javaClass.simpleName}: ${e.message}")
                        } finally { expBusy = false; expDialog = false; refresh() }
                    }.start()
                }) { Text(if (expBusy) "导出中…" else "确认导出（明文）") }
            },
            dismissButton = { TextButton(onClick = { expDialog = false }) { Text("取消") } },
        )
    }

    // ---------------- 弹窗：导出结果（★ 用完尽快删） ----------------
    expReport?.let { rep ->
        AlertDialog(
            onDismissRequest = { expReport = null },
            title = { Text(if (rep.optBoolean("ok")) "导出完成 · 明文包" else "导出失败") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (!rep.optBoolean("ok")) {
                        Text(rep.optString("error"), style = Neph.type.body)
                    } else {
                        Text(rep.optString("file"), style = Neph.type.bodyStrong)
                        Text("大小 ${rep.optLong("bytes")} B · md5 ${rep.optString("md5")}", style = Neph.type.label, color = Neph.colors.muted)
                        Text("DB 完整性：${rep.optString("integrity")}", style = Neph.type.label, color = Neph.colors.muted)
                        Text("\n内容清单：", style = Neph.type.bodyStrong)
                        Text(rep.optJSONObject("counts")?.toString(2) ?: "", style = Neph.type.label, color = Neph.colors.muted)
                        Text("\n包含密钥：${if (rep.optBoolean("withKeys")) "已带 ${rep.optInt("keyCount")} 把明文密钥" else "未带（默认）"}", style = Neph.type.caption, color = Neph.colors.danger)
                        Text("当前为明文包，使用后请尽快删除以防泄露", style = Neph.type.caption, color = Neph.colors.danger)
                        val nt = rep.optJSONArray("notes") ?: org.json.JSONArray()
                        if (nt.length() > 0) {
                            Text("\n说明 / 未搬项：", style = Neph.type.bodyStrong)
                            for (i in 0 until nt.length()) Text(nt.optString(i), style = Neph.type.label, color = Neph.colors.muted)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { expReport = null; refresh() }) { Text("知道了") } },
        )
    }
}

// ---------------- 执行（后台线程，UI 只更新结果） ----------------

private fun doExport(
    ctx: android.content.Context, opts: BackupManager.Options, pass: String,
    say: (String) -> Unit, refresh: () -> Unit,
) {
    Thread {
        if (opts.keys && pass.isBlank()) { say("备份包含 API Key 时必须设置加密口令"); return@Thread }
        val r = BackupManager.exportNative(ctx, opts, pass, "backup")
        if (r.ok) { Prefs.backupLastAt = System.currentTimeMillis(); say("出包${r.file}（${human(r.bytes)}）\n${r.manifest}") }
        else say("${r.error}")
        refresh()
    }.start()
}

/** ★★ r209：导出到 SAF 选定的文档 Uri（ACTION_CREATE_DOCUMENT） */
private fun doExportToUri(
    ctx: android.content.Context, uri: android.net.Uri, opts: BackupManager.Options, pass: String,
    say: (String) -> Unit, refresh: () -> Unit,
) {
    Thread {
        if (opts.keys && pass.isBlank()) { say("备份包含 API Key 时必须设置加密口令"); return@Thread }
        val r = BackupManager.exportToUri(ctx, uri, opts, pass, "backup")
        if (r.ok) { Prefs.backupLastAt = System.currentTimeMillis(); say("SAF 另存为${r.file}（${human(r.bytes)}）\n${r.manifest}") }
        else say("${r.error}")
        refresh()
    }.start()
}

private fun runRestore(
    ctx: android.content.Context, bytes: ByteArray, mode: BackupManager.Mode, pass: String,
    say: (String) -> Unit, refresh: () -> Unit,
) {
    Thread {
        val r = BackupManager.restore(ctx, bytes, mode, pass)
        say(if (r.ok) "${r.applied}${if (r.snapshot.isNotBlank()) "｜还原前快照：${r.snapshot}" else ""}" else "${r.error}")
        refresh()
    }.start()
}

// ---------------- 小部件 ----------------

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    GlassCard(color = Neph.colors.surface, shape = MaterialTheme.shapes.medium, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
            Text(title, style = Neph.type.bodyStrong)
            content()
        }
    }
}

@Composable
private fun CheckRow(label: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    SettingsCheckboxRow(label, checked, onChecked)
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    SettingsToggleRow(label, checked, onChange)
}

@Composable
private fun BigBtn(label: String, modifier: Modifier = Modifier, a11yLabel: String = label, onClick: () -> Unit) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.heightIn(min = 48.dp).a11yButton(a11yLabel),
        contentPadding = PaddingValues(horizontal = Neph.spacing.space2, vertical = Neph.spacing.space2),
    ) {
        Text(label, style = Neph.type.bodyStrong)
    }
}

/** ★★ r294：主线程 Handler —— 后台线程发 Toast / 更新 UI 状态统一走它（✗ 绝不在非 Looper 线程弹 Toast） */
private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

private fun fmtAt(at: Long): String =
    if (at <= 0) "?" else SimpleDateFormat("MM-dd HH:mm", Locale.ROOT).format(Date(at))

private fun human(b: Long): String = when {
    b >= (1L shl 20) -> String.format(Locale.US, "%.2f MB", b / 1048576.0)
    b >= (1L shl 10) -> String.format(Locale.US, "%.1f KB", b / 1024.0)
    else -> "$b B"
}
