package btm.m.hyperstatus.ui.util

import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.BlurDefaults
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.ProgressiveBlur
import top.yukonga.miuix.kmp.blur.progressiveTextureBlur
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

/**
 * 顶栏渐进模糊统一参数（照搬参考项目 TopBarBlurConfig）。
 */
object TopBarBlurConfig {
    /** 模糊半径（dp），模糊最强处的强度 */
    const val BlurRadius: Float = 20f

    /**
     * 渐变曲线指数：1 = 线性；>1 让变化集中到「清晰端」（顶栏底部只剩很窄一段在过渡，
     * 视觉上就是一道硬分界），<1 则集中到「强模糊端」。这里用线性，让模糊沿整条顶栏匀开。
     */
    const val GradientCurve: Float = 1f

    /** 渐进模糊的结束比例：越大，模糊区越往下延伸，与清晰区的分界越分散 */
    const val GradientEndFraction: Float = 1f

    /** 顶栏 surface 背景混合透明度（0~1），越大栏越实 */
    const val SurfaceAlpha: Float = 0.45f

    /** 滚动渐显距离；0 = 顶栏常驻完整模糊 */
    val ScrollFadeDistance: Dp = 0.dp

}

/**
 * 建立可被 [top.yukonga.miuix.kmp.blur.layerBackdrop] 采样的背景层。
 * 不在支持 RuntimeShader 的设备上返回 null，此时所有模糊自动降级为不透明。
 */
@Composable
fun rememberBlurBackdrop(): LayerBackdrop? {
    if (!isRuntimeShaderSupported() || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
        return null
    }
    // 0.9.5 的官方写法：直接传背景色，不再手写 drawRect/drawContent
    return rememberLayerBackdrop(
        backgroundColor = MiuixTheme.colorScheme.surface,
    )
}

@Composable
@ReadOnlyComposable
fun isInDarkTheme(): Boolean {
    val surface = MiuixTheme.colorScheme.surface
    val luminance = 0.2126f * surface.red + 0.7152f * surface.green + 0.0722f * surface.blue
    return luminance < 0.5f
}

/**
 * 带渐进模糊的顶栏容器。
 */
@Composable
fun BlurredBar(
    backdrop: LayerBackdrop?,
    blurEnabled: Boolean,
    scrollBehavior: ScrollBehavior? = null,
    fadeIn: (() -> Float)? = null,
    content: @Composable () -> Unit,
) {
    val blurActive = blurEnabled && backdrop != null
    val scrollFadePx = with(LocalDensity.current) { TopBarBlurConfig.ScrollFadeDistance.toPx() }
    Box {
        if (blurActive) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer {
                        alpha = if (fadeIn != null) {
                            fadeIn()
                        } else if (scrollFadePx > 0f) {
                            scrollBehavior?.state
                                ?.let { (-it.contentOffset / scrollFadePx).coerceIn(0f, 1f) }
                                ?: 1f
                        } else {
                            1f
                        }
                    }
                    .progressiveTextureBlur(
                        backdrop = backdrop,
                        shape = RectangleShape,
                        gradient = ProgressiveBlur.Top.copy(
                            endFraction = TopBarBlurConfig.GradientEndFraction,
                            curve = TopBarBlurConfig.GradientCurve,
                        ),
                        blurRadius = TopBarBlurConfig.BlurRadius,
                        colors = BlurDefaults.blurColors(
                            blendColors = listOf(
                                BlendColorEntry(
                                    color = MiuixTheme.colorScheme.surface
                                        .copy(TopBarBlurConfig.SurfaceAlpha),
                                ),
                            ),
                        ),
                    ),
            )
        }
        content()
    }
}

/**
 * 每页列表共用的滚动行为。调用方必须同时给列表传 `overscrollEffect = null`，
 * 否则 Compose 自带的拉伸和 miuix 的阻尼会在两端打架。
 */
fun Modifier.pageScrollModifiers(
    showTopAppBar: Boolean,
    topAppBarScrollBehavior: ScrollBehavior,
): Modifier = this
    .scrollEndHaptic()
    .overScrollVertical()
    .then(
        if (showTopAppBar) {
            Modifier.nestedScroll(topAppBarScrollBehavior.nestedScrollConnection)
        } else {
            Modifier
        }
    )

@Composable
fun pageContentPadding(
    innerPadding: PaddingValues,
    outerPadding: PaddingValues,
    isWideScreen: Boolean,
    extraTop: Dp = 0.dp,
    extraStart: Dp = 0.dp,
    extraEnd: Dp = 0.dp,
    extraBottom: Dp = 0.dp,
): PaddingValues {
    val topPadding = innerPadding.calculateTopPadding() + extraTop
    val bottomPadding = if (isWideScreen) {
        outerPadding.calculateBottomPadding() + extraBottom +
            WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() +
            WindowInsets.captionBar.asPaddingValues().calculateBottomPadding()
    } else {
        outerPadding.calculateBottomPadding() + extraBottom
    }
    return remember(topPadding, bottomPadding, extraStart, extraEnd) {
        PaddingValues(
            top = topPadding,
            start = extraStart,
            end = extraEnd,
            bottom = bottomPadding,
        )
    }
}

/** 半透明玻璃的混合色令牌（来自参考项目） */
object ColorBlendToken {
    val Pured_Regular_Light = listOf(
        BlendColorEntry(Color(0x340034F9)),
    )
}
