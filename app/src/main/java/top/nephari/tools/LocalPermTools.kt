package top.nephari.tools

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.Prefs
import top.nephari.priv.CameraCaptureActivity
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * ★★ r190 · `local` 域「一次运行时权限」一批（B 组）的实现
 *
 * 口径（作者 2026-09-27 · 任务卡「AB 组都做功能」B 组清单）：
 *   · `local_contacts`  —— 要 `READ_CONTACTS`（运行时）；**只读姓名 / 电话**，别全量倒
 *   · `local_media`     —— 要 `READ_MEDIA_IMAGES` / `READ_MEDIA_AUDIO`（13+；<13 用 READ_EXTERNAL_STORAGE）；
 *                          列**名 / 大小 / 时间**，✗ 不读内容
 *   · `local_bluetooth` —— 要 `BLUETOOTH_CONNECT` / `BLUETOOTH_SCAN`（12+）；列已配对；扫描**限时并停**
 *   · `local_camera`    —— ★ **零权限**：走 `ACTION_IMAGE_CAPTURE`（**弹系统相机**）；拍完把图交给模型看；
 *                          ✗ **不做免界面拍照**（不申请 CAMERA —— 声明了反而会让 ACTION_IMAGE_CAPTURE 也要权限）
 *   · `local_call`      —— ★ **只做 `ACTION_DIAL`（弹拨号盘）**；✗ **不做 `ACTION_CALL`（直接拨）**（误拨风险）
 *
 * ★ 形态（照定案）：**不给单独开关** ⇒ 归「本地工具」**域总闸**；能力清单逐条 ✅/⚠️/✗；
 *   **闸 = 系统权限本身**（没授权 ⇒ 用不了 ⇒ **如实报 ＋ 给跳转**；✗ 不静默假装、✗ 不自造第二套开关）。
 * ★ 收尾口径：本轮授予的权限要**撤掉回到默认**（验收后 pm revoke）。
 */
object LocalPermTools {

    // ---------------- 权限助手（供 LocalTools.capability / 页面「去授权」共用） ----------------

    fun granted(ctx: Context, perm: String): Boolean =
        runCatching { ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    /** 读媒体需要的运行时权限（13+ 分图片/音频；<13 走 READ_EXTERNAL_STORAGE） */
    fun mediaPerms(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_AUDIO)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)

    /** 蓝牙需要的运行时权限（12+ 要 CONNECT/SCAN；<12 是 normal，无需运行时申请） */
    fun btPerms(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        else arrayOf()

    fun hasBtAdapter(ctx: Context): Boolean = runCatching {
        ctx.getSystemService(BluetoothManager::class.java)?.adapter != null
    }.getOrDefault(false)

    fun canHandle(ctx: Context, action: String): Boolean = runCatching {
        ctx.packageManager.queryIntentActivities(Intent(action), 0).isNotEmpty()
    }.getOrDefault(false)

    private fun missing(ctx: Context, perms: Array<String>): List<String> =
        perms.filter { !granted(ctx, it) }

    /** 人类名（权限 → 中文）—— 如实报给模型/用户用 */
    fun cn(perm: String): String = when (perm) {
        Manifest.permission.READ_CONTACTS -> "读联系人(READ_CONTACTS)"
        Manifest.permission.READ_MEDIA_IMAGES -> "读图片(READ_MEDIA_IMAGES)"
        Manifest.permission.READ_MEDIA_AUDIO -> "读音频(READ_MEDIA_AUDIO)"
        Manifest.permission.READ_EXTERNAL_STORAGE -> "读外置存储(READ_EXTERNAL_STORAGE)"
        Manifest.permission.BLUETOOTH_CONNECT -> "蓝牙连接(BLUETOOTH_CONNECT)"
        Manifest.permission.BLUETOOTH_SCAN -> "蓝牙扫描(BLUETOOTH_SCAN)"
        Manifest.permission.ACCESS_FINE_LOCATION -> "精确位置(ACCESS_FINE_LOCATION)"
        Manifest.permission.ACCESS_COARSE_LOCATION -> "大致位置(ACCESS_COARSE_LOCATION)"
        else -> perm
    }

    fun needs(ctx: Context, perms: Array<String>): String =
        "（缺：" + missing(ctx, perms).joinToString("、") { cn(it) } + "）"

    // ---------------- 派发（只被 LocalTools.run 调；闸在 ToolRegistry） ----------------

    fun run(t: LocalTool, ctx: Context?, argsJson: String?): String {
        if (ctx == null) return "本地工具没接上 App 上下文 —— 如实失败（App 未初始化）"
        return when (t) {
            LocalTool.CONTACTS -> contacts(ctx, argsJson)
            LocalTool.MEDIA -> media(ctx, argsJson)
            LocalTool.BLUETOOTH -> bluetooth(ctx, argsJson)
            LocalTool.CAMERA -> camera(ctx, argsJson)
            LocalTool.CALL -> call(ctx, argsJson)
            else -> "（$t 不由 LocalPermTools 处理）"
        }
    }

    // ================= ① 联系人（READ_CONTACTS）: search / read =================

    private fun contacts(ctx: Context, argsJson: String?): String {
        if (!granted(ctx, Manifest.permission.READ_CONTACTS))
            return "读不到联系人：**没有 READ_CONTACTS（读联系人）运行时权限**。" +
                "★ 给跳转：到【设置 → 本地工具】点「联系人」旁的「去授权」（会弹框）；" +
                "或在系统设置 → 应用 → Nephari → 权限 → 联系人 里给。✗ 没授权**如实报**，不假装读到。"

        val kind = arg(argsJson, "kind").ifBlank { "search" }.lowercase()
        val q = arg(argsJson, "query").ifBlank { arg(argsJson, "arg") }
        val limit = (optInt(argsJson, "limit") ?: 20).coerceIn(1, 100)
        return when (kind) {
            "read", "list", "全部", "看", "all" -> contactsQuery(ctx, null, limit, "读取")
            else -> {
                if (q.isBlank()) return "缺少参数 query（要搜的姓名 / 号码片段）"
                contactsQuery(ctx, q, limit, "搜索")
            }
        }
    }

    private fun contactsQuery(ctx: Context, query: String?, limit: Int, verb: String): String {
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val proj = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
        )
        val sel = if (query == null) null
        else "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR " +
            "${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ?"
        val selArgs = if (query == null) null else arrayOf("%$query%", "%$query%")
        val cur = runCatching {
            ctx.contentResolver.query(
                uri, proj, sel, selArgs,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC",
            )
        }.getOrNull() ?: return "查联系人失败（系统没回游标）—— 如实报"

        val rows = ArrayList<String>()
        var total = 0
        val seen = HashSet<String>()
        cur.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0)?.trim().orEmpty()
                val num = c.getString(1)?.trim().orEmpty()
                if (name.isBlank() && num.isBlank()) continue
                total++
                val key = name + "|" + num
                if (!seen.add(key)) continue
                if (rows.size < limit) rows += (name.ifBlank { "(无姓名)" }) + "　" + num
            }
        }
        if (total == 0)
            return if (query == null) "联系人：**0 条**（这台机器没有联系人）—— 如实报"
            else "没搜到匹配「$query」的联系人 —— 如实报（可能真没有，或没给权限）"
        val sb = StringBuilder()
        sb.append("联系人").append(verb)
            .append(if (query != null) "（关键字「$query」）" else "")
            .append("：命中 $total 条")
        if (rows.size < total) sb.append("，列出前 ${rows.size} 条")
        sb.append('\n')
        rows.forEach { sb.append("· ").append(it).append('\n') }
        sb.append("★ 只读**姓名 / 电话**（不读邮箱 / 地址 / 备注等）；✗ 不全量倒。")
        return sb.toString().trimEnd()
    }

    // ================= ② 媒体（READ_MEDIA_IMAGES / READ_MEDIA_AUDIO）: images / audio =================

    private fun media(ctx: Context, argsJson: String?): String {
        val kind = arg(argsJson, "kind").ifBlank { "images" }.lowercase()
        return when (kind) {
            "audio", "音频", "music", "音乐" -> {
                if (!granted(ctx, audioPerm()))
                    return "读不到音频：**没有 " + cn(audioPerm()) + " 权限**。" + MEDIA_JUMP
                mediaQuery(ctx, false, (optInt(argsJson, "limit") ?: 50).coerceIn(1, 200))
            }
            else -> {
                if (!granted(ctx, Manifest.permission.READ_MEDIA_IMAGES) && Build.VERSION.SDK_INT >= 33)
                    return "读不到图片：**没有 " + cn(Manifest.permission.READ_MEDIA_IMAGES) + " 权限**。" + MEDIA_JUMP
                if (Build.VERSION.SDK_INT < 33 && !granted(ctx, Manifest.permission.READ_EXTERNAL_STORAGE))
                    return "读不到图片：**没有 " + cn(Manifest.permission.READ_EXTERNAL_STORAGE) + " 权限**。" + MEDIA_JUMP
                mediaQuery(ctx, true, (optInt(argsJson, "limit") ?: 50).coerceIn(1, 200))
            }
        }
    }

    private fun audioPerm(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private val MEDIA_JUMP =
        "★ 给跳转：到【设置 → 本地工具】点「媒体」旁的「去授权」（会弹框）；" +
            "或在系统设置 → 应用 → Nephari → 权限 → 音乐和音频 / 照片和视频 里给。"

    private fun mediaQuery(ctx: Context, images: Boolean, limit: Int): String {
        val uri = if (images) MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val cols = ArrayList<String>().apply {
            add(MediaStore.MediaColumns.DISPLAY_NAME)
            add(MediaStore.MediaColumns.SIZE)
            add(MediaStore.MediaColumns.DATE_ADDED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) add(MediaStore.MediaColumns.RELATIVE_PATH)
            if (!images) add(MediaStore.Audio.Media.DURATION)
            if (images) {
                add(MediaStore.Images.Media.WIDTH)
                add(MediaStore.Images.Media.HEIGHT)
            }
        }.toTypedArray()

        val cur = runCatching {
            ctx.contentResolver.query(uri, cols, null, null, "${MediaStore.MediaColumns.DATE_ADDED} DESC")
        }.getOrNull() ?: return (if (images) "图片" else "音频") + "查询失败（系统没回游标）—— 如实报"

        val rows = ArrayList<String>()
        var total = 0
        cur.use { c ->
            while (c.moveToNext()) {
                total++
                if (rows.size >= limit) continue
                val name = c.getString(c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)) ?: "?"
                val size = c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE))
                val date = c.getLong(c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED))
                val path = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                    c.getString(c.getColumnIndexOrThrow(MediaStore.MediaColumns.RELATIVE_PATH)) else null
                var extra = ""
                if (images) {
                    val w = c.getInt(c.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH))
                    val h = c.getInt(c.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT))
                    if (w > 0 && h > 0) extra = "　${w}×${h}"
                } else {
                    val d = c.getLong(c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION))
                    if (d > 0) extra = "　" + fmtDur(d)
                }
                rows += name + "　" + fmtBytes(size) + "　" + fmtDate(date) + extra +
                    (path?.takeIf { it.isNotBlank() }?.let { "　[$it]" } ?: "")
            }
        }
        val label = if (images) "图片" else "音频"
        if (total == 0) return "$label：**0 个**（这台机器没有可读的$label）—— 如实报"
        val sb = StringBuilder()
        sb.append("媒体·$label：共 $total 个")
        if (rows.size < total) sb.append("，列出最新 ${rows.size} 个")
        sb.append('\n')
        rows.forEach { sb.append("· ").append(it).append('\n') }
        sb.append("★ 只列**名 / 大小 / 时间**（图片另附尺寸、音频附时长），✗ **不读内容**（不取缩略图 / 不把二进制塞进上下文）。")
        return sb.toString().trimEnd()
    }

    // ================= ③ 蓝牙（BLUETOOTH_CONNECT / BLUETOOTH_SCAN）: paired / scan =================

    private fun bluetoothAdapter(ctx: Context): BluetoothAdapter? =
        runCatching { ctx.getSystemService(BluetoothManager::class.java)?.adapter }.getOrNull()

    private fun bluetooth(ctx: Context, argsJson: String?): String {
        val ad = bluetoothAdapter(ctx)
            ?: return "✗ 本机没有蓝牙适配器（BluetoothAdapter = null）—— 用不了，如实报"
        val kind = arg(argsJson, "kind").ifBlank { "paired" }.lowercase()

        // 12+ 读/扫描要 BLUETOOTH_CONNECT / BLUETOOTH_SCAN（★ isEnabled 也要 CONNECT）
        val needConnect = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !granted(ctx, Manifest.permission.BLUETOOTH_CONNECT)
        val needScan = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !granted(ctx, Manifest.permission.BLUETOOTH_SCAN)
        if (kind in setOf("paired", "bonded", "list", "已配对") && needConnect)
            return "读不到已配对设备：**没有 " + cn(Manifest.permission.BLUETOOTH_CONNECT) + " 权限**。" + BT_JUMP
        if (kind in setOf("scan", "扫描", "discover") && needScan)
            return "扫描不了：**没有 " + cn(Manifest.permission.BLUETOOTH_SCAN) + " 权限**。" + BT_JUMP

        val enabled = runCatching { ad.isEnabled }.getOrDefault(false)
        if (!enabled) return "蓝牙**没开**（BluetoothAdapter.isEnabled = false）—— 请到系统里先打开蓝牙，再调本工具（如实报）"

        return when (kind) {
            "scan", "扫描", "discover" -> btScan(ctx, ad, (optInt(argsJson, "seconds") ?: 8).coerceIn(3, 20))
            else -> btPaired(ad)
        }
    }

    private val BT_JUMP =
        "★ 给跳转：到【设置 → 本地工具】点「蓝牙」旁的「去授权」（会弹框：附近的设备）；" +
            "或在系统设置 → 应用 → Nephari → 权限 → 附近的设备 里给。"

    private fun btPaired(ad: BluetoothAdapter): String {
        val bonded = runCatching { ad.bondedDevices }.getOrNull()
        if (bonded.isNullOrEmpty()) return "已配对设备：**0 个**（这台机器没有已配对的蓝牙设备）—— 如实报"
        val sb = StringBuilder("已配对蓝牙设备：${bonded.size} 个\n")
        bonded.forEach { d ->
            val name = runCatching { d.name }.getOrNull() ?: "(无名称)"
            // ★★ r288：✗ **不给 MAC / 地址**（隐私）—— 只给设备名 / 类型 / 配对状态
            sb.append("· ").append(name)
                .append("　").append(devType(runCatching { d.bluetoothClass?.majorDeviceClass }.getOrNull()))
                .append("　").append(bondName(runCatching { d.bondState }.getOrDefault(BluetoothDevice.BOND_NONE)))
                .append('\n')
        }
        sb.append("★ 只列**已配对**（★ 只给**设备名 / 类型 / 配对状态**，✗ **不给 MAC / 地址**）；✗ 不主动连接、不传数据。")
        return sb.toString().trimEnd()
    }

    private fun btScan(ctx: Context, ad: BluetoothAdapter, seconds: Int): String {
        val found = LinkedHashMap<String, String>()
        val done = CountDownLatch(1)
        val recv = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                when (i?.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        @Suppress("DEPRECATION")
                        val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                        val rssi = i.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE)
                        if (d != null) {
                            val name = runCatching { d.name }.getOrNull() ?: "(无名称)"
                            val typ = devType(runCatching { d.bluetoothClass?.majorDeviceClass }.getOrNull())
                            // ★★ r288：✗ **不给 MAC / 地址**（隐私）—— 按「名 + 类型 + 序号」去重
                            found[name + "#" + typ + "#" + found.size] = name + "　" + typ +
                                (if (rssi != Short.MIN_VALUE) "　RSSI ${rssi}dBm" else "")
                        }
                    }
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> done.countDown()
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        val started = runCatching {
            ContextCompat.registerReceiver(ctx, recv, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            ad.startDiscovery()      // 12+ 要 BLUETOOTH_SCAN
        }.getOrDefault(false)
        if (!started) {
            runCatching { ctx.unregisterReceiver(recv) }
            return "启动蓝牙扫描失败（可能没权限 / 蓝牙被关）—— 如实报" + BT_JUMP
        }
        // ★ 限时：到点（或系统报 discovery finished）就 **停**
        runCatching { done.await(seconds.toLong(), TimeUnit.SECONDS) }
        runCatching { ad.cancelDiscovery() }          // ★ 一定停
        runCatching { ctx.unregisterReceiver(recv) }
        val sb = StringBuilder("蓝牙扫描：约 ${seconds}s，发现 ${found.size} 个设备（★ 到点已**停止**扫描）\n")
        if (found.isEmpty()) sb.append("（本次没发现设备 —— 如实报；周围可能没有可发现的设备，或需再试）\n")
        found.values.forEach { sb.append("· ").append(it).append('\n') }
        sb.append("★ 只**发现**（★ 只给**设备名 / 类型 / 信号**，✗ **不给 MAC / 地址**），✗ 不连接、不配对、不传数据；扫描**限时且已停**。")
        return sb.toString().trimEnd()
    }

    private fun devType(major: Int?): String = when (major) {
        BluetoothClassAudio.HEADSET -> "耳机/音频"
        BluetoothClassAudio.PHONE -> "手机"
        BluetoothClassAudio.COMPUTER -> "电脑"
        BluetoothClassAudio.NETWORK -> "网络"
        BluetoothClassAudio.IMAGING -> "影像"
        BluetoothClassAudio.WEARABLE -> "穿戴"
        BluetoothClassAudio.TOY -> "玩具"
        BluetoothClassAudio.HEALTH -> "健康"
        else -> "其他"
    }

    /** 蓝牙 major device class 常量（避免额外 import BluetoothClass） */
    private object BluetoothClassAudio {
        const val HEADSET = 0x0400   // AUDIO_VIDEO | WEARABLE_HEADSET(0x04)
        const val PHONE = 0x0200     // PHONE
        const val COMPUTER = 0x0100
        const val NETWORK = 0x0300
        const val IMAGING = 0x0600
        const val WEARABLE = 0x0700
        const val TOY = 0x0800
        const val HEALTH = 0x0900
    }

    private fun bondName(s: Int): String = when (s) {
        BluetoothDevice.BOND_BONDED -> "已配对"
        BluetoothDevice.BOND_BONDING -> "配对中"
        else -> "未配对"
    }

    // ================= ④ 相机（★ 零权限 · ACTION_IMAGE_CAPTURE 弹系统相机）: capture =================

    private fun camera(ctx: Context, argsJson: String?): String {
        val kind = arg(argsJson, "kind").ifBlank { "capture" }.lowercase()
        if (kind !in setOf("capture", "拍照", "take", "photo")) return "不认识的 kind：$kind（相机只有 capture）"
        if (!canHandle(ctx, MediaStore.ACTION_IMAGE_CAPTURE))
            return "✗ 本机没有能处理拍照的系统相机 App（ACTION_IMAGE_CAPTURE 无 handler）⇒ 用不了，如实报"
        return capture(ctx)
    }

    private fun capture(ctx: Context): String {
        // ★ 交给 App 内的透明壳 Activity 去 startActivityForResult（工具本身拿不到 onActivityResult）
        CameraCaptureActivity.reset()
        try {
            ctx.startActivity(
                Intent(ctx, CameraCaptureActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (t: Throwable) {
            return "拉起系统相机失败：" + t.javaClass.simpleName + ": " + t.message + " —— 如实报"
        }
        val latch = CameraCaptureActivity.latch
        val ok = runCatching { latch?.await(90, TimeUnit.SECONDS) ?: false }.getOrDefault(false)
        val json = CameraCaptureActivity.resultJson
        if (!ok || json.isNullOrBlank())
            return "已把**系统相机**弹起来了，但 90s 内**没等到结果**（可能没拍 / 相机被关 / 没返回）—— 如实报，不假装拍到。" +
                "★ 再试可重调本工具。"
        val o = runCatching { JSONObject(json) }.getOrNull()
        if (o == null) return "拿到相机回调但解析失败：$json —— 如实报"
        if (!o.optBoolean("ok", false))
            return "系统相机**没返回照片**：" + o.optString("reason", "未知") + " —— 如实报（不假装拍到）"
        val path = o.optString("path")
        return "已通过**系统相机**拍到一张照片 ✅（ACTION_IMAGE_CAPTURE · **零权限**、✗ 不是免界面拍照）\n" +
            "· 文件：" + path + "\n" +
            "· 大小：" + fmtBytes(o.optLong("bytes")) +
            (if (o.optInt("w", 0) > 0) "　尺寸：" + o.optInt("w") + "×" + o.optInt("h") else "") + "\n" +
            "★ 图已存到 App 私有目录（files/captures/），可**交给模型看**（按路径作为图片输入）；" +
            "✗ 相机界面是系统弹的，拍照动作由用户完成（本工具**不**做免界面拍照）。"
    }

    // ================= ⑤ 拨号（★ 只 ACTION_DIAL；✗ 不 ACTION_CALL）: — =================

    private fun call(ctx: Context, argsJson: String?): String {
        val num = arg(argsJson, "number").ifBlank { arg(argsJson, "arg") }.ifBlank { arg(argsJson, "text") }
        if (num.isBlank()) return "缺少参数 number（要拨的号码）"
        val i = Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(num)))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!runCatching { ctx.packageManager.queryIntentActivities(i, 0).isNotEmpty() }.getOrDefault(false))
            return "✗ 本机没有能处理拨号的 App ⇒ 用不了，如实报"
        return try {
            ctx.startActivity(i)
            "已打开**拨号盘**，号码：$num\n" +
                "★ 只是**拨号盘带上号码**，**没有拨出去** —— 要用户自己按拨打键。" +
                "（★ 本工具**只做 ACTION_DIAL**；✗ **不做 ACTION_CALL**（直接拨）—— 误拨风险，且“会真做事”的一律交用户点确认。）"
        } catch (t: Throwable) {
            "打开拨号盘失败：" + t.javaClass.simpleName + ": " + t.message + " —— 如实报"
        }
    }

    // ================= 小工具 =================

    private fun obj(argsJson: String?): JSONObject =
        runCatching { JSONObject(argsJson ?: "{}") }.getOrElse { JSONObject() }

    private fun arg(argsJson: String?, key: String): String = obj(argsJson).optString(key, "").trim()

    private fun optInt(argsJson: String?, key: String): Int? {
        val o = obj(argsJson)
        if (!o.has(key)) return null
        return when (val v = o.opt(key)) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        }
    }

    private fun fmtBytes(b: Long): String {
        if (b < 0) return "?"
        val mb = b / 1024.0 / 1024.0
        return when {
            mb >= 1024 -> String.format(Locale.ROOT, "%.2f GB", mb / 1024.0)
            mb >= 1 -> String.format(Locale.ROOT, "%.1f MB", mb)
            else -> String.format(Locale.ROOT, "%d KB", b / 1024)
        }
    }

    private fun fmtDate(sec: Long): String =
        if (sec <= 0) "?" else java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA)
            .format(java.util.Date(sec * 1000L))

    private fun fmtDur(ms: Long): String {
        val s = ms / 1000
        val m = s / 60
        return if (m >= 60) "${m / 60}时${m % 60}分" else "${m}分${s % 60}秒"
    }
}
