package top.nephari.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.DpOffset
import androidx.compose.runtime.Composable

/**
 * ★★ r249 补（作者 2026-09-29 09:44）：「会话页 ⋮ 菜单位置太固定 ⇒ 不跟手」的修法。
 *
 * 病根（✗ 不是动画慢、也不是响应延迟）：`DropdownMenu` 挂在**整行 / 整气泡**的 Box 上
 *   ⇒ 菜单永远贴在**容器的左下角**弹（列宽多大、行多高，位置就固定在那儿），
 *   手指点右上角的 ⋮ 也一样 ⇒ 看起来「菜单不跟手」。
 *
 * 修法：记下**按下点**，把菜单 `offset` 到按下点 ⇒ **手指点哪儿、菜单从哪儿冒出来**：
 *   · 点某行的 ⋮ ⇒ 按下点就在那个按钮上（菜单从按钮附近展开、贴按钮下沿）
 *   · 长按某行 / 长按某条消息 ⇒ 按下点就是手指落点
 *
 * ★ 边界：靠右的按钮 ⇒ 交给 Material3 的 `DropdownMenu` 自己收进屏内（右对齐、必要时左移）——
 *   我们只负责把**起点**挪到按下点，✗ 不自己写越界逻辑。
 */

/**
 * 记录按下位置（本节点局部坐标，px）。★ 走 `PointerEventPass.Initial` ⇒ **不消费**事件，
 * 与 `clickable` / `combinedClickable` 并存（✗ 不抢点击、不影响长按）。
 */
fun Modifier.trackPress(onPos: (Offset) -> Unit): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val e = awaitPointerEvent(PointerEventPass.Initial)
            if (e.type == PointerEventType.Press) {
                e.changes.firstOrNull()?.let { onPos(it.position) }
            }
        }
    }
}

/**
 * 把「按下点」换算成 `DropdownMenu(offset = …)` 需要的 [DpOffset]。
 *
 * Material3 的 `DropdownMenu` 默认锚在**父容器左下角**（父容器底部往下）⇒
 * 想让它出现在按下点，横向加 `touch.x`、纵向加 `touch.y - 容器高`（把基准提到容器顶部那一行）。
 * ★ 未记录到按下点（Offset.Zero）⇒ 返回 0（退回默认位置，✗ 不崩）。
 */
@Composable
fun menuOffsetAt(touch: Offset, hostHeightPx: Int): DpOffset {
    val d = LocalDensity.current
    if (touch == Offset.Zero || hostHeightPx <= 0) return DpOffset.Zero
    return with(d) { DpOffset(touch.x.toDp(), (touch.y - hostHeightPx).toDp()) }
}
