package top.nephari.a11y

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * ★★ r175（2026-09-27）：本 App 自己的【无障碍服务】= 给三档补上「眼睛和手」
 *
 * 口径：内部设计文档 §6（作者 00:49–00:53 定）
 *   · 无障碍**跟「档」不是一回事** —— 它是本 App 的一个 `AccessibilityService` ＋ **用户手动授权**，
 *     **一开就对所有档同时生效**（不装到某一档里）
 *   · ⇒ 「哪几档能用无障碍」是**许可层**的事（走 `ui` 域 + `TierRouter` 唯一判口）
 *   · 用途 = `ui.*` 动作域（读节点树 / 点击 / 输入 / 手势 / 滚动）**最前一位执行器**（不需 root / 不需连接）
 *
 * ★ 三条纪律（本类只做「服务本体」这一件事）：
 *   ① 不消费事件（`onAccessibilityEvent` 空实现）—— 我们只把它当执行器，不监听用户
 *   ② 开 / 关都**如实记录**（onServiceConnected / onUnbind / onDestroy）
 *   ③ 关掉 ⇒ **即刻失效**（[INSTANCE] 立刻置空，不留缓存）
 */
class NephariA11yService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        INSTANCE = this
        Log.i(TAG, "无障碍服务**已连接** ⇒ ui.* 眼睛和手可用（component=${componentFlat()}）")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // ★ 有意留空：本服务是**执行器**，不监听用户操作（不采集、不上报）
    }

    override fun onInterrupt() {
        Log.i(TAG, "无障碍服务 onInterrupt")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        INSTANCE = null
        Log.i(TAG, "无障碍服务**已断开**（onUnbind）⇒ ui.* 立刻失效")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        INSTANCE = null
        Log.i(TAG, "无障碍服务 onDestroy ⇒ 已失效")
        super.onDestroy()
    }

    companion object {
        const val TAG = "NephariA11y"

        /** ★ 当前活着的服务实例；null = 没开（关掉即置空 ⇒ 无缓存） */
        @Volatile
        var INSTANCE: NephariA11yService? = null
            private set

        /** 组件扁平名（adb 自开无障碍 `settings put secure enabled_accessibility_services` 用） */
        const val COMPONENT_FLAT = "top.nephari/top.nephari.a11y.NephariA11yService"

        fun componentFlat(): String = COMPONENT_FLAT
    }
}
