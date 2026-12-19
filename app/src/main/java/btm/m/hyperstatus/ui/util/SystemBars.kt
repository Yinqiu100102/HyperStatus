package btm.m.hyperstatus.ui.util

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/**
 * 让所有页面共用一套系统栏外观（对齐 HyperOS 3.0 的页面表现）：
 *
 * - 状态栏 / 导航栏透明，内容延伸到栏下面（edge-to-edge）；
 * - 图标明暗只看当前 Compose 主题（MiuixTheme 的 surface 亮度），
 *   不再依赖 Activity theme 里写死的 windowLightStatusBar；
 * - 主题在 App 内切换（跟随系统 / 浅色 / 深色）时立即更新。
 *
 * 之前只有二级页面调了 enableEdgeToEdge()，主页面没调，且三个 Activity 的
 * style 都把 windowLightStatusBar 写死成 true：深色模式下从二级页面返回主页，
 * 状态栏图标会变回深色，和深色背景融在一起看不清。这里统一由主题决定明暗，
 * 三个页面和页面切换前后保持一致。
 */
@Composable
fun ApplySystemBars(dark: Boolean) {
    val view = LocalView.current
    SideEffect {
        val window = view.context.findActivity()?.window ?: return@SideEffect
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, view)
        controller.isAppearanceLightStatusBars = !dark
        controller.isAppearanceLightNavigationBars = !dark
        @Suppress("DEPRECATION")
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
