package btm.m.hyperstatus.ui.component

import androidx.compose.animation.core.SpringSpec
import top.yukonga.miuix.kmp.anim.folmeSpring

/**
 * 分页导航动画。
 *
 * 直接调用 MiuiX（澎湃 folme）的 [folmeSpring]，不再自己手写 stiffness / dampingRatio。
 * 参数取 MiuiX 自己弹窗进入动画用的那一组（DialogMotion#enterSpec：damping 0.8 / response 0.3），
 * 这是库里最接近「页面级转场」的一组值，比自己凑系数靠谱。
 *
 * folme 弹簧没有固定时长：距离越远越快，两项跳转不会显得松散，三项也不会拖。
 */
internal val PagerNavigationSpringSpec: SpringSpec<Float> = folmeSpring<Float>(
    damping = 0.8f,
    response = 0.3f,
    visibilityThreshold = 0.5f,
)
