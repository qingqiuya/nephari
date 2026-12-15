package top.nephari.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

/**
 * ★★ 开源许可页（设置 → 关于 → 开源许可）
 *
 * 内容不是写死在代码里的：读 `assets/licenses/open-source-notices.txt`，
 * 那份文件由 `tools/gen-license-notices.sh` 从仓库根部的 `THIRD_PARTY_LICENSES.md`、
 * `NOTICE` 与 `licenses/` 合成 —— 改文档就能改这里，不会出现「文档更新了、App 里还是旧的」。
 *
 * 为什么单独一页而不是塞进「关于」：许可证正文有几十 KB，混在版本信息里翻不动；
 * 而且分发二进制（Apache-2.0 / MIT / GPL）本来就要求「随分发提供声明全文」，得让用户真能读到。
 */
@Composable
internal fun LicensesScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current

    // 一次性读进内存：几十 KB 纯文本，滚动时不必反复走 AssetManager
    val body = remember {
        runCatching {
            ctx.assets.open(LICENSES_ASSET).bufferedReader().use { it.readText() }
        }.getOrElse { e ->
            "许可证文件读取失败（$LICENSES_ASSET）：${e.message}"
        }
    }

    SettingsSubPage("开源许可", onBack) { pad: PaddingValues ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(pad)
                // ★ 单段落长文本：整体滚动，不做懒加载，省得行高/选中被打断
                .verticalScroll(rememberScrollState())
                .padding(Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            Text(
                "Nephari 以 Apache License 2.0 发布。下面这份清单与各家许可证正文会随安装包一起" +
                    "分发，长按可以选中、复制。",
                style = Neph.type.footnote,
                color = Neph.colors.muted,
                modifier = Modifier.fillMaxWidth(),
            )
            SelectionContainer {
                Text(
                    body,
                    style = Neph.type.footnote,
                    color = Neph.colors.text,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/** 与 `tools/gen-license-notices.sh` 的产物路径必须一致 */
private const val LICENSES_ASSET = "licenses/open-source-notices.txt"

/** 供「关于」页跳转用的一行入口；单独抽出，避免关于页也去拼路径 */
@Composable
internal fun LicensesEntry(onOpen: () -> Unit) {
    NavRow(
        title = "开源许可",
        subtitle = "第三方组件清单与许可证全文",
        onClick = onOpen,
        modifier = Modifier.a11yButton("查看开源许可"),
    )
}

/** 本项目的版权行（关于页脚注用） */
internal fun copyrightLine(): String = "© 2026 The Nephari Project · Apache License 2.0"
