package top.nephari.ui

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import top.nephari.ui.NephButton as Button
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import top.nephari.Prefs
import top.nephari.bootstrap.EnvInstaller
import top.nephari.priv.PrivilegeManager
import top.nephari.priv.su.SuBackend

/**
 * ★★ 特权通道卡片（设置页用）—— 2026-11-27（su-inside-poc）
 *   自研 root helper（HelperMain / LocalSocket / token / dex）**整个删掉**，只剩一条路：
 *   **App 进程内直接 `su`**（宿主 root 通道）＋ `busybox unshare -m` + chroot（沙盒通道）。
 *   · 总开关 = su 档授权（`Prefs.rootGranted`）；勾上就试 `su`，拿得到 uid=0 即可用
 *   · 状态：可用（uid 0）/ 不可用（具体原因）/ 未授权
 *   · 砂盒状态（cap.chroot）直接来自 SuBackend
 *   · 不再有「点火」「点火命令」「dex 落点」——没有常驻进程，就没有点火这回事
 */
@Composable
fun PrivilegeCard() {
    val ctx = LocalContext.current.applicationContext
    var enabled by remember { mutableStateOf(Prefs.rootGranted) }
    var available by remember { mutableStateOf(PrivilegeManager.available()) }
    var detail by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    // ★ r4：运行环境（Debian rootfs）状态
    var envText by remember { mutableStateOf(EnvInstaller.text) }
    var envPercent by remember { mutableStateOf(EnvInstaller.percent) }
    var envBusy by remember { mutableStateOf(EnvInstaller.busy) }

    LaunchedEffect(Unit) {
        while (true) {
            available = PrivilegeManager.available()
            enabled = Prefs.rootGranted
            envText = EnvInstaller.text
            envPercent = EnvInstaller.percent
            envBusy = EnvInstaller.busy
            delay(2000)
        }
    }

    val statusWord = when {
        !enabled -> "未授权（总开关关）"
        available -> "可用（uid 0 · 进程内 su）"
        else -> "不可用（无 root / KernelSU 未放行本 App）"
    }

    NephSectionHeader("root 通道（进程内 su）")
    GlassCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // ---------------- 总开关 = su 通道授权 ----------------
            SettingsToggleRow(
                "总开关", enabled, { v ->
                    Prefs.rootGranted = v
                    enabled = v
                    Thread { available = PrivilegeManager.available() }.start()
                },
                description = "默认关闭。关闭时无法使用 su 提权能力；开启后将尝试请求 su 授权（系统授权弹窗允许后生效）。",
            )
            HorizontalDivider()
            Text(
                "通道状态：$statusWord",
                fontWeight = FontWeight.Medium,
                color = if (available && enabled) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "su = " + (top.nephari.priv.su.SuShell.suArgv().firstOrNull() ?: "?") +
                    " · busybox = " + (SuBackend.busybox() ?: "未找到") +
                    " · 沙盒 rootfs = " + SuBackend.rootfsDir(),
                style = Neph.type.label, color = Neph.colors.muted,
            )
            if (detail.isNotEmpty()) {
                Text(detail, style = Neph.type.body, color = Neph.colors.muted)
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(enabled = !busy, onClick = {
                    busy = true
                    Thread {
                        val r = PrivilegeManager.startHelper()
                        available = r.ok
                        detail = (if (r.ok) "" else "") + r.output
                        busy = false
                    }.start()
                }) { Text(if (busy) "…" else "检测 su 通道") }

                OutlinedButton(onClick = {
                    Thread {
                        available = PrivilegeManager.available()
                        val id = PrivilegeManager.call("id")
                        detail = (id.data ?: id.error ?: "").trim()
                        busy = false
                    }.start()
                }) { Text("看 uid") }

                OutlinedButton(onClick = {
                    Thread {
                        val r = PrivilegeManager.chrootStatus()
                        detail = (r.data ?: r.error ?: "").trim()
                    }.start()
                }) { Text("看沙盒状态") }
            }

            Text(
                "采用进程内直接 su 模式：需要 root 特权时直接调用 su 执行；" +
                    "沙盒通过 busybox unshare 隔离挂载并 chroot，无需常驻后台服务进程。",
                style = Neph.type.label,
                color = Neph.colors.muted,
            )

            // ---------------- ★ r4：运行环境（Debian） ----------------
            HorizontalDivider()
            Text("运行环境（Debian）", fontWeight = FontWeight.Medium)
            Text(
                envText + if (envPercent in 0..100) "  $envPercent%" else "",
                style = Neph.type.label,
                color = Neph.colors.muted,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !envBusy, onClick = {
                    Thread { EnvInstaller.provision(ctx) }.start()
                }) { Text(if (envBusy) "…" else "装/修运行环境") }

                OutlinedButton(enabled = !envBusy, onClick = {
                    Thread { EnvInstaller.runStage2(ctx) }.start()
                }) { Text("补第二阶段") }
            }
            Text(
                "首次使用：Debian 从 APK 内置素材展开（约 500M，需 1G 余量）；" +
                    "第二阶段（dpkg）要先有 su 通道。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
        }
    }
}
