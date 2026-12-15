package top.nephari.ui

import android.graphics.BitmapFactory
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.ui.NephButton as Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import top.nephari.ui.NephTextButton as TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.nephari.data.UserProfile
import top.nephari.data.UserProfileStore
import java.io.File

/**
 * ★★ r210（乙-19）：设置 →【用户档案】（★ 全局一份 · 用户可改 · 模型可读 · 头像自定义）
 *
 * 依据：内部设计文档 §「2026-09-27 21:09 追加：用户档案」
 *   · 编辑：名字 / 称呼 · ★ 头像（本地选图，✗ 上传）· 简介 · ★ 自定义键值条目（增删改）
 *   · ★ 隐私提示写进界面（档案会随提示发给模型 ⇒ ✗ 别放敏感信息）
 *   · ★ 全局一份（✗ 不绑人格）—— 换人格看到的都是同一份
 *
 * 头像选取走系统选择器（`ACTION_OPEN_DOCUMENT`，mime 为图片）⇒ **零特殊权限**；
 * 选定后把图片**拷进 App 私有目录**（✗ 不上传）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UserProfilePageScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    UserProfileStore.init(ctx)   // 幂等兜底（正常 MainActivity 里 Prefs.init 已初始化）

    var tick by remember { mutableStateOf(0) }
    fun refresh() { tick++ }

    // 编辑态（从存储灌一次；保存后仍是它）
    var name by remember { mutableStateOf("") }
    var call by remember { mutableStateOf("") }
    var bio by remember { mutableStateOf("") }
    var extras by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var avatarPath by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }

    if (!loaded) {
        val p = UserProfileStore.get()
        name = p.name; call = p.call; bio = p.bio; extras = p.extras; avatarPath = p.avatarPath
        loaded = true
    }

    // ★ 头像：★ r275 走**相册**（Photo Picker）⇒ 拷进私有目录（✗ 上传）
    val pickAvatar = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val path = UserProfileStore.adoptAvatar(ctx, uri)
        if (path != null) {
            avatarPath = path
            msg = "头像已更新，只保存在本机"
        } else {
            msg = "这张图片读不出来，换一张试试"
        }
        refresh()
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            NephTopBar("用户档案", onBack)
        }
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(Neph.spacing.space4).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            Text(
                "档案全局只存一份，所有人格共用；模型可以读取，随时都能改。",
                style = Neph.type.body, color = Neph.colors.primary,
            )

            // ---------------- 头像 ----------------
            GlassRow(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    Text("头像", style = Neph.type.bodyStrong)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space4)) {
                        AvatarView(avatarPath)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                            OutlinedButton(onClick = { pickAvatar.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) { Text("从相册选择") }
                            if (avatarPath.isNotBlank()) {
                                TextButton(onClick = {
                                    UserProfileStore.clearAvatar(ctx); avatarPath = ""; msg = "已清除头像"; refresh()
                                }) { Text("清除", color = Neph.colors.danger) }
                            }
                        }
                    }
                    Text("只保存在本机私有目录，不会被上传", style = Neph.type.label, color = Neph.colors.muted)
                }
            }

            // ---------------- 名字 / 称呼 / 简介 ----------------
            OutlinedTextField(
                value = call, onValueChange = { call = it },
                label = { Text("称呼（模型该怎么叫你，如「示例用户」）") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = name, onValueChange = { name = it },
                label = { Text("名字（真名/全名，可选）") },
                singleLine = true, modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = bio, onValueChange = { bio = it },
                label = { Text("个性签名（会显示在抽屉顶部档案卡）") },
                minLines = 2, modifier = Modifier.fillMaxWidth(),
            )

            // ---------------- ★ 自定义键值条目 ----------------
            GlassRow(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    Text("自定义条目", style = Neph.type.bodyStrong)
                    if (extras.isEmpty()) {
                        Text("还没有条目，点下方「添加条目」新建。", style = Neph.type.label, color = Neph.colors.muted)
                    }
                    extras.forEachIndexed { idx, pair ->
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                            OutlinedTextField(
                                value = pair.first, onValueChange = { v ->
                                    extras = extras.toMutableList().also { it[idx] = v to it[idx].second }
                                },
                                label = { Text("键") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = pair.second, onValueChange = { v ->
                                    extras = extras.toMutableList().also { it[idx] = it[idx].first to v }
                                },
                                label = { Text("值") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                            )
                            TextButton(onClick = { extras = extras.toMutableList().also { it.removeAt(idx) } }) {
                                Text("删除条目", color = Neph.colors.danger)
                            }
                        }
                    }
                    TextButton(onClick = { extras = extras + ("" to "") }) { Text("添加条目") }
                }
            }

            // ---------------- ★ 隐私提示（写进界面） ----------------
            Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
                Text(
                    UserProfileStore.PRIVACY_NOTE,
                    style = Neph.type.body, color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(Neph.spacing.space3),
                )
            }

            // ---------------- 保存 ----------------
            Button(
                onClick = {
                    val cleaned = extras.map { it.first.trim() to it.second.trim() }
                        .filter { it.first.isNotBlank() || it.second.isNotBlank() }
                    val ok = UserProfileStore.save(UserProfile(name = name, call = call, bio = bio, avatarPath = avatarPath, extras = cleaned))
                    msg = if (ok) "已保存，模型可以读取" else "保存失败，请再试一次"
                    if (ok) { extras = cleaned; Toast.makeText(ctx, "用户档案已保存", Toast.LENGTH_SHORT).show() }
                    refresh()
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("保存") }

            if (msg.isNotEmpty()) {
                Text(msg, style = Neph.type.label, color = Neph.colors.primary)
            }

            Text(
                "称呼等摘要会随系统提示带给模型；模型也能用 user_profile_get 工具读取完整档案（只读，不会改动）。\n" +
                    "档案全局唯一，新建或切换人格都共用这一份。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
        }
    }
}

/** 圆形头像预览（没设 → 占位一个「未设」圆） */
@Composable
private fun AvatarView(path: String) {
    val bmp = remember(path) {
        runCatching {
            if (path.isBlank()) null
            else File(path).takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.absolutePath) }
        }.getOrNull()
    }
    Box(
        modifier = Modifier.size(72.dp).clip(CircleShape)
            .background(MaterialTheme.colorScheme.surface),
        contentAlignment = Alignment.Center,
    ) {
        if (bmp != null) {
            Image(bitmap = bmp.asImageBitmap(), contentDescription = "头像", modifier = Modifier.fillMaxSize())
        } else {
            Text("未设置", style = Neph.type.label, color = Neph.colors.muted)
        }
    }
}
