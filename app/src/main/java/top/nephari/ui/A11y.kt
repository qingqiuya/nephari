package top.nephari.ui

import androidx.compose.foundation.layout.sizeIn
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

/**
 * ★★ r239（乙-50 · A10）：**无障碍（TalkBack 读码）集中助手** —— 全 App 语义入口**只此一处**
 *   （⛔ 不许在各页面里各写一套 `semantics{}`；要改口径就改这里）
 *
 * 针对的问题（开工单）：
 *   · 图标按钮 ✗ 不许读成「按钮」（要有名字）
 *   · 有状态的控件（收藏 / 已归档 / 分支切换）⇒ 名字里要含**状态**
 *   · 自定义组件（[ModernSlider] / ToolPill / 语音条 / 抽屉项）⇒ 报得出「是什么 + 当前值」
 *   · 装饰性图标 ⇒ **别让读屏念废话**（[a11yDecorative]）
 *   · 动态内容（流式 / 工具结果）⇒ **礼貌**公告（[a11yLivePolite]），✗ 别疯狂打断
 *   · 小图标按钮 ⇒ 触达尺寸 ≥48dp（[a11yTouchTarget]）
 *
 * ⚠️ 口径：**只为读屏补语义，✗ 不动视觉、✗ 不动点击行为**（只加 Modifier）。
 */

/**
 * 图标按钮：读得出名字（`role=Button`）＋**可选状态**（如「已收藏」「第 2 个回答，共 3 个」）。
 * 名字与状态合并成一句：`label，state`（读屏一次念完，✗ 不分成两截）。
 */
fun Modifier.a11yButton(label: String, state: String? = null): Modifier =
    this.semantics(mergeDescendants = true) {
        contentDescription = if (state.isNullOrBlank()) label else "$label，$state"
        role = Role.Button
    }

/**
 * 只补「角色=按钮」＋可选状态（**名字交给子节点文字自己念**）—— 用于文字按钮 / 药丸：
 * 子节点已有可见文字（「模型」「搜索」「技能」）⇒ 再塞 contentDescription 会**念两遍**，故这里不塞。
 */
fun Modifier.a11yRoleButton(state: String? = null): Modifier =
    this.semantics {
        role = Role.Button
        if (!state.isNullOrBlank()) stateDescription = state
    }

/** 装饰性元素：**读屏整块跳过**（✗ 别念「图片」「按钮」之类的废话） */
fun Modifier.a11yDecorative(): Modifier = this.clearAndSetSemantics {}

/**
 * 动态公告（**礼貌**模式）：读屏**等空闲了再念** —— 用于流式消息 / 工具结果 / 阶段变化。
 * ⚠️ 用 Polite（✗ 不用 Assertive）：内容连续变化时不会每帧打断用户。
 */
fun Modifier.a11yLivePolite(): Modifier = this.semantics { liveRegion = LiveRegionMode.Polite }

/**
 * 触达尺寸 ≥48dp（无障碍标准）：给**小而透明的图标按钮**（附件 ✕ / 输入栏小圆键）用。
 * ⚠️ 尺寸修饰符要放在 `.size()` **之前**才生效（否则被显式尺寸钉死）；密排小图标键能直接改成 48 更好。
 * ★ M3 `IconButton` 本身已保 48dp 触达 ⇒ 只有自定义 Box 键需要它。
 */
fun Modifier.a11yTouchTarget(): Modifier = this.sizeIn(minWidth = 48.dp, minHeight = 48.dp)

/** 组（焦点顺序用）：整块作为**一次遍历单元**，读屏从上到下、从主到次走 */
fun Modifier.a11yTraversalGroup(): Modifier = this.semantics { isTraversalGroup = true }

/**
 * ★★ r256：开关行（权限声明页「单个权限独立开关」）—— 读屏报「是什么 ＋ App 侧开关 ＋ 开/关」。
 *   用来给带 [androidx.compose.material3.Switch] 的行补一句语义；✗ 不动视觉、✗ 不动点击。
 *   ⚠️ 行外层挂这个（`mergeDescendants=true`）⇒ 整行作为**一个**可读项，✗ 不把中文名/开关分开念。
 */
fun Modifier.a11ySwitch(label: String, checked: Boolean): Modifier =
    this.semantics(mergeDescendants = true) {
        contentDescription = "$label，App 侧开关，" + (if (checked) "已开启" else "已关闭")
        role = Role.Switch
    }

/** 显式最小触达尺寸（备选手法：给需要硬保底的节点用） */
fun Modifier.a11yMinTouch(): Modifier = this.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
