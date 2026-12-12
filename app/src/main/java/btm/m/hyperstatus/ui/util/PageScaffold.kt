package btm.m.hyperstatus.ui.util

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.rememberPullToRefreshState
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 本项目每个页面统一套用的框架（照搬参考项目 PageScaffold）：
 *
 * 顺序固定为——背景层与顶栏是否透明、Scaffold 与窗口 insets、
 * BlurredBar/TopAppBar 这一对、内容上盖一层 layerBackdrop、
 * 最后是 `overscrollEffect = null` 的列表（miuix 阻尼滚动要求）。
 */
@Composable
fun PageScaffold(
    title: String,
    isBlurEnabled: Boolean,
    extraBottomPadding: Dp = 0.dp,
    onBack: (() -> Unit)? = null,
    actions: @Composable () -> Unit = {},
    pinned: (@Composable ColumnScope.() -> Unit)? = null,
    topGlow: Color? = null,
    refreshing: Boolean = false,
    onRefresh: (() -> Unit)? = null,
    content: LazyListScope.() -> Unit,
) {
    val scrollBehavior = MiuixScrollBehavior()
    val listState = rememberLazyListState()
    val backdrop = rememberBlurBackdrop()
    val blurActive = isBlurEnabled && backdrop != null
    val barColor = if (blurActive || topGlow != null) {
        Color.Transparent
    } else {
        MiuixTheme.colorScheme.surface
    }

    // 用 Scaffold 默认的 popupHost（MiuixPopupHost）：OverlayDropdownPreference 等
    // overlay 弹窗都依赖它渲染，之前用空实现会让气泡弹不出来。
    Scaffold(
        topBar = {
            // 不再用 fadeIn 做「滚动才出现」——那会让未滚动时 alpha=0，关于页完全看不到模糊。
            // 现在所有页面一律常驻满强度模糊。
            BlurredBar(
                backdrop = backdrop,
                blurEnabled = blurActive,
                scrollBehavior = scrollBehavior,
            ) {
                // 所有页面统一用 TopAppBar：关于页也要有标题和同样的渐进模糊
                TopAppBar(
                    title = title,
                    modifier = Modifier.tabletColumn(),
                    color = barColor,
                    scrollBehavior = scrollBehavior,
                    navigationIcon = { if (onBack != null) PageBackButton(onBack) },
                    actions = { actions() },
                )
            }
        },
        contentWindowInsets = WindowInsets.systemBars.add(WindowInsets.displayCutout)
            .only(WindowInsetsSides.Horizontal),
    ) { innerPadding ->
        Box(
            modifier = (if (blurActive) Modifier.layerBackdrop(backdrop) else Modifier)
                .then(
                    if (topGlow == null) {
                        Modifier
                    } else {
                        Modifier.drawBehind {
                            // 顶部柔光，随滚动渐隐；只读状态，只有 draw 重跑
                            val scrolled = if (listState.firstVisibleItemIndex > 0) {
                                1f
                            } else {
                                listState.firstVisibleItemScrollOffset / (size.height / 3f)
                            }
                            val fade = 1f - scrolled.coerceIn(0f, 1f)
                            if (fade <= 0f) return@drawBehind
                            val center = Offset(size.width / 2f, -size.width * .15f)
                            val r = size.width * .95f
                            scale(1.15f, .75f, center) {
                                drawCircle(
                                    Brush.radialGradient(
                                        0f to topGlow.copy(alpha = .42f * fade),
                                        .35f to topGlow.copy(alpha = .22f * fade),
                                        .7f to topGlow.copy(alpha = .06f * fade),
                                        1f to Color.Transparent,
                                        center = center,
                                        radius = r,
                                    ),
                                    radius = r,
                                    center = center,
                                )
                            }
                        }
                    }
                ),
        ) {
            // 底部额外留 150dp 可滑动空间，避免内容贴到底
            val bottomSpace = 150.dp
            val bottom = innerPadding.calculateBottomPadding() + extraBottomPadding + bottomSpace
            val listBlock: @Composable () -> Unit = {
                if (pinned == null) {
                    PageList(
                        state = listState,
                        scrollBehavior = scrollBehavior,
                        contentPadding = PaddingValues(
                            top = innerPadding.calculateTopPadding(),
                            bottom = bottom,
                        ),
                        content = content,
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(top = innerPadding.calculateTopPadding()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        pinned()
                        PageList(
                            state = listState,
                            scrollBehavior = scrollBehavior,
                            contentPadding = PaddingValues(bottom = bottom),
                            content = content,
                        )
                    }
                }
            }

            if (onRefresh != null) {
                // 下拉刷新由 MiuiX 提供：指示器展开、旋转、完成回落都是库的动画
                PullToRefresh(
                    isRefreshing = refreshing,
                    onRefresh = onRefresh,
                    pullToRefreshState = rememberPullToRefreshState(),
                    topAppBarScrollBehavior = scrollBehavior,
                    refreshTexts = listOf("下拉刷新", "松开刷新", "正在刷新", "刷新完成"),
                ) {
                    listBlock()
                }
            } else {
                listBlock()
            }
        }
    }
}

@Composable
private fun PageList(
    state: LazyListState,
    scrollBehavior: ScrollBehavior,
    contentPadding: PaddingValues,
    content: LazyListScope.() -> Unit,
) {
    LazyColumn(
        state = state,
        overscrollEffect = null,
        modifier = Modifier
            .fillMaxSize()
            .tabletColumn()
            .pageScrollModifiers(showTopAppBar = true, topAppBarScrollBehavior = scrollBehavior),
        contentPadding = contentPadding,
        content = content,
    )
}

/** 平板（sw >= 600dp）上限制成中间可读列，手机不受影响 */
@Composable
fun Modifier.tabletColumn(): Modifier =
    if (LocalConfiguration.current.smallestScreenWidthDp < 600) {
        this
    } else {
        fillMaxWidth().wrapContentWidth().widthIn(max = 720.dp)
    }

@Composable
fun PageBackButton(onBack: () -> Unit) {
    IconButton(onClick = onBack) {
        val layoutDirection = LocalLayoutDirection.current
        Icon(
            modifier = Modifier.graphicsLayer {
                if (layoutDirection == LayoutDirection.Rtl) scaleX = -1f
            },
            imageVector = MiuixIcons.Symbol.Back.toImageVector(),
            contentDescription = "返回",
            tint = MiuixTheme.colorScheme.onBackground,
        )
    }
}
