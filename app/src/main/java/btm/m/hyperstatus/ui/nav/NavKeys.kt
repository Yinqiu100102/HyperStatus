package btm.m.hyperstatus.ui.nav

import kotlinx.serialization.Serializable
import top.yukonga.miuix.kmp.nav.core.NavKey

/**
 * 应用内的导航目的地。
 *
 * 用 MiuiX 的 NavDisplay 承载，页面转场由 NavTransitions 提供
 * （澎湃 4 的滑入 + 圆角裁剪 + 预测性返回），不再为子页单开 Activity。
 *
 * 注意：miuix-nav 的 rememberNavBackStack 依赖 kotlinx.serialization 保存返回栈，
 * 所以整条路由层级都必须是 @Serializable。
 */
@Serializable
sealed interface AppKey : NavKey {
    /** 首页 + 四个标签页（自带底部导航栏） */
    @Serializable
    data object Main : AppKey

    /** 功能 → 小横条功能 */
    @Serializable
    data object Pill : AppKey

    /** 功能 → 状态栏功能 */
    @Serializable
    data object StatusBar : AppKey
}
