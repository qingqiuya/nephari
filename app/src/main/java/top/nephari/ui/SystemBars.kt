package top.nephari.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.WindowInsetsController

/**
 * ★★ beta 0.5.5：**状态栏图标的亮/暗跟着主题走**（2026-11-27；作者：「手机状态栏看不到了」）
 *
 * 病根：`themes.xml` 里是 `android:Theme.Material.NoActionBar`（**深色**主题，statusBarColor=#101418）
 * ⇒ 系统默认把状态栏图标画成**浅色**（给深底准备的）。但 App 自己的界面是浅色的、而且 edge-to-edge
 * 直接把背景画到状态栏底下 ⇒ **浅色图标压在浅色背景上**，等于看不见（时间、电量、信号全糊掉）。
 *
 * 以前偶尔"看着还行"，是 MIUI 自己按背景亮度猜了一次——猜不中就丢，不能靠它。
 * 这里改成**我们自己说清楚**：主题亮 ⇒ 深色图标；主题暗 ⇒ 浅色图标。系统栏颜色透明，
 * 让 App 自己的背景铺上去（`statusBarsPadding` 那套照旧生效）。
 */
object SystemBars {

    fun apply(view: View?, dark: Boolean) {
        val window = activityOf(view?.context)?.window ?: return
        // 背景还给 App（不然 Android 14 及以下会出现一条深色顶条）
        runCatching {
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.TRANSPARENT
        }
        val lightIcons = dark   // 暗底 ⇒ 浅色图标
        if (Build.VERSION.SDK_INT >= 30) {
            val c = window.insetsController
            if (c != null) {
                val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                c.setSystemBarsAppearance(if (!lightIcons) mask else 0, mask)
            }
        } else {
            @Suppress("DEPRECATION")
            run {
                val light = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                val cur = window.decorView.systemUiVisibility
                window.decorView.systemUiVisibility =
                    if (!lightIcons) (cur or light) else (cur and light.inv())
            }
        }
    }

    private fun activityOf(c: Context?): Activity? {
        var cur = c
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return null
    }
}
