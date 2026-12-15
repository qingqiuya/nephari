package top.nephari.ui

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.VisualTransformation

/**
 * ★★ 2026-11-29（作者：「全局输入框圆角统一」）：**全 App 输入框唯一入口**。
 *
 * 问题现场（grep 实测）：93 处 `OutlinedTextField(`，只有 1 处自己给了 `shape`，
 * 其余全吃 M3 的默认 —— 而 M3 的输入框默认圆角是 `shapes.extraSmall`（本项目 = 2dp，
 * 那个 token 的语义是**徽标/小 chip**），于是：卡片 10dp、按钮 10dp、**输入框 2dp**，硬邦邦地凹一块。
 *
 * 口径（设计稿 §4.2 圆角尺度）：输入框 = `r3` = **10dp** = `MaterialTheme.shapes.medium`。
 *
 * 做法：不再去 93 个调用点逐个补 `shape = …`（补了也拦不住下次新写的），而是照
 * `Buttons.kt` / `FloatingSurfaces.kt` 那套**同一个套路**：包一层、签名与 M3 一致，
 * 各文件用 `import top.nephari.ui.NephTextField as OutlinedTextField` 接进来 ⇒ 零调用点改动。
 * 守卫脚本 `tools/check-ui-components.py` 已把这条加进 WRAPPERS（直连 M3 会被判违规）。
 *
 * ✗ 不加别的默认值：颜色/内距/字阶一律沿用 M3 与本项目主题，这里**只管圆角**一件事。
 */
@Composable
fun NephTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    textStyle: TextStyle = LocalTextStyle.current,
    label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    prefix: @Composable (() -> Unit)? = null,
    suffix: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    interactionSource: MutableInteractionSource? = null,
    shape: Shape = MaterialTheme.shapes.medium,
    colors: TextFieldColors = OutlinedTextFieldDefaults.colors(),
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        enabled = enabled,
        readOnly = readOnly,
        textStyle = textStyle,
        label = label,
        placeholder = placeholder,
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        prefix = prefix,
        suffix = suffix,
        supportingText = supportingText,
        isError = isError,
        visualTransformation = visualTransformation,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        singleLine = singleLine,
        maxLines = maxLines,
        minLines = minLines,
        interactionSource = interactionSource,
        shape = shape,
        colors = colors,
    )
}
