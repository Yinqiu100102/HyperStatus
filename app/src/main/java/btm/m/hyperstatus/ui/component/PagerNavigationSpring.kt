package btm.m.hyperstatus.ui.component

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import kotlin.math.sqrt

/**
 * 分页导航共用的 spring spec（miuix 的 PagerNavigationSpringSpec）。
 *
 * 用 tween 就必须告诉它“走多久”，而“跳得越远越慢”会让两页的跳转显得松散、三页更拖；
 * spring 没有时长，距离自己决定速度。
 */
internal val PagerNavigationSpringSpec: SpringSpec<Float> = spring(
    stiffness = 322.2f,
    dampingRatio = 32.31f / (2f * sqrt(322.2f)),
    visibilityThreshold = 0.5f,
)
