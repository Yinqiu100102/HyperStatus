package btm.m.hyperstatus

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.core.animate
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import btm.m.hyperstatus.ui.component.PagerNavigationSpringSpec
import btm.m.hyperstatus.ui.util.PageScaffold
import btm.m.hyperstatus.ui.util.isInDarkTheme
import btm.m.hyperstatus.ui.util.rememberBlurBackdrop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.FloatingNavigationBar
import top.yukonga.miuix.kmp.basic.FloatingNavigationBarItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.HomeScreen
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.icon.symbol.Tune
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import androidx.compose.foundation.MutatePriority
import kotlin.coroutines.coroutineContext

class MainActivity : ComponentActivity() {

    private lateinit var ui: UiPrefs
    private val refreshTick = mutableIntStateOf(0)

    // ---------- 后台操作 ----------

    private fun runSu(cmd: String, okMsg: String, onDone: (String) -> Unit) {
        Thread {
            val msg = try {
                val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
                val code = p.waitFor()
                if (code == 0) okMsg else "失败（code=$code）"
            } catch (t: Throwable) {
                "失败：${t.javaClass.simpleName}"
            }
            runOnUiThread { onDone(msg) }
        }.start()
    }

    private fun grant(onDone: (String) -> Unit) = runSu(
        "pm grant $packageName android.permission.WRITE_SECURE_SETTINGS",
        "已授权",
        onDone,
    )

    private fun restartSystemUI(onDone: (String) -> Unit) =
        runSu("pkill -f com.android.systemui", "已重启系统界面", onDone)

    override fun onResume() {
        super.onResume()
        refreshTick.intValue++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = UiPrefs(this)

        setContent {
            var themeMode by remember { mutableIntStateOf(ui.themeMode) }
            var floatingNav by remember { mutableStateOf(ui.floatingNav) }
            var blurEnabled by remember { mutableStateOf(ui.blurEnabled) }

            LaunchedEffect(refreshTick.intValue) {
                themeMode = ui.themeMode
                floatingNav = ui.floatingNav
                blurEnabled = ui.blurEnabled
            }

            val controller = remember(themeMode) {
                ThemeController(UiPrefs.modeOf(themeMode))
            }

            MiuixTheme(controller = controller) {
                MainScreen(
                    themeMode = themeMode,
                    floatingNav = floatingNav,
                    blurEnabled = blurEnabled,
                    onThemeMode = { themeMode = it; ui.themeMode = it },
                    onFloatingNav = { floatingNav = it; ui.floatingNav = it },
                    onBlur = { blurEnabled = it; ui.blurEnabled = it },
                )
            }
        }
    }

    // ---------- Settings.Global ----------

    private fun rdInt(key: String, def: Int): Int = try {
        Settings.Global.getInt(contentResolver, key, def)
    } catch (t: Throwable) {
        def
    }

    private fun wrInt(key: String, value: Int): String? = try {
        Settings.Global.putInt(contentResolver, key, value)
        if (Settings.Global.getInt(contentResolver, key, Int.MIN_VALUE) != value) {
            "写入被拒绝"
        } else null
    } catch (t: Throwable) {
        "写入失败：${t.javaClass.simpleName}"
    }

    private fun hasGrant(): Boolean =
        checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") ==
            PackageManager.PERMISSION_GRANTED

    /**
     * 真的去问一次 SystemUI「模块还活着吗」。
     *
     * 不能看 hidepill_enabled：那是业务开关，模块没被 LSPosed 注入时它照样是 1。
     * 这里用 HookStatus 的握手，只有钩子实际运行才会回话。
     */
    private suspend fun detectActivation(): Activation {
        // 两次尝试：刚重启完系统界面时，钩子可能还没挂上 ContentObserver
        repeat(2) { attempt ->
            val code = withContext(Dispatchers.IO) {
                HookStatus.probe(this@MainActivity, 1500L)
            }
            when (code) {
                HookStatus.ACTIVE -> return Activation.Active
                HookStatus.NO_PERMISSION -> return Activation.NoPermission
            }
            if (attempt == 0) delay(700)
        }
        return Activation.Inactive
    }

    // ---------- 主界面 ----------

    private val pageCount = 4

    @Composable
    private fun MainScreen(
        themeMode: Int,
        floatingNav: Boolean,
        blurEnabled: Boolean,
        onThemeMode: (Int) -> Unit,
        onFloatingNav: (Boolean) -> Unit,
        onBlur: (Boolean) -> Unit,
    ) {
        val scope = rememberCoroutineScope()
        val pagerState = rememberPagerState(pageCount = { pageCount })
        val backdrop = rememberBlurBackdrop()

        var selectedIndex by remember { mutableIntStateOf(0) }
        var isNavigating by remember { mutableStateOf(false) }
        var navJob by remember { mutableStateOf<Job?>(null) }

        var enabled by remember { mutableStateOf(rdInt(Config.KEY_ENABLED, 1) != 0) }
        var err by remember { mutableStateOf<String?>(null) }
        var granted by remember { mutableStateOf(hasGrant()) }
        var autoGranted by remember { mutableStateOf(false) }

        // 激活状态必须实测，不能跟着 enabled 走
        var activation by remember { mutableStateOf(Activation.Checking) }
        var hookSeen by remember { mutableStateOf(0L) }
        var hookCount by remember { mutableIntStateOf(0) }
        var checkTick by remember { mutableIntStateOf(0) }

        LaunchedEffect(refreshTick.intValue) {
            granted = hasGrant()
            enabled = rdInt(Config.KEY_ENABLED, 1) != 0
        }

        LaunchedEffect(refreshTick.intValue, checkTick) {
            activation = Activation.Checking
            activation = detectActivation()
            hookSeen = HookStatus.lastSeen(this@MainActivity)
            hookCount = HookStatus.hookCount(this@MainActivity)
            android.util.Log.i(
                "HidePill",
                "activation=$activation seen=$hookSeen hooks=$hookCount",
            )
        }

        fun apply(e: String?) {
            err = e
            granted = hasGrant()
        }

        LaunchedEffect(Unit) {
            if (!hasGrant() && !autoGranted) {
                autoGranted = true
                grant {
                    apply(it)
                    // 首次启动时检测往往先于授权完成，拿到权限后要重测一次
                    checkTick++
                }
            }
        }

        LaunchedEffect(pagerState.currentPage) {
            if (!isNavigating && selectedIndex != pagerState.currentPage) {
                selectedIndex = pagerState.currentPage
            }
        }

        fun goToPage(index: Int) {
            if (index == selectedIndex) return
            navJob?.cancel()
            selectedIndex = index
            isNavigating = true
            navJob = scope.launch {
                val myJob = coroutineContext.job
                try {
                    pagerState.scroll(MutatePriority.UserInput) {
                        val li = pagerState.layoutInfo
                        val pageSize = (li.pageSize + li.pageSpacing).toFloat()
                        val currentDistance =
                            index - pagerState.currentPage - pagerState.currentPageOffsetFraction
                        val scrollPixels = currentDistance * pageSize
                        var previousValue = 0f
                        animate(
                            initialValue = 0f,
                            targetValue = scrollPixels,
                            animationSpec = PagerNavigationSpringSpec,
                        ) { currentValue, _ ->
                            previousValue += scrollBy(currentValue - previousValue)
                        }
                    }
                    if (pagerState.currentPage != index) {
                        pagerState.scrollToPage(index)
                    }
                } finally {
                    if (navJob == myJob) {
                        isNavigating = false
                        if (pagerState.currentPage != index) {
                            selectedIndex = pagerState.currentPage
                        }
                    }
                }
            }
        }

        BackHandler(enabled = selectedIndex != 0) { goToPage(0) }

        val labels = listOf("首页", "功能", "主题", "关于")
        val icons = listOf(
            MiuixIcons.Symbol.HomeScreen.toImageVector(),
            MiuixIcons.Symbol.Tune.toImageVector(),
            MiuixIcons.Symbol.Settings.toImageVector(),
            MiuixIcons.Symbol.Info.toImageVector(),
        )

        Scaffold(
            bottomBar = {
                when {
                    // 悬浮导航栏
                    floatingNav -> {
                        FloatingNavigationBar {
                            labels.forEachIndexed { index, label ->
                                FloatingNavigationBarItem(
                                    selected = selectedIndex == index,
                                    onClick = { goToPage(index) },
                                    icon = icons[index],
                                    label = label,
                                )
                            }
                        }
                    }

                    // 标准导航栏
                    else -> {
                        NavigationBar {
                            labels.forEachIndexed { index, label ->
                                NavigationBarItem(
                                    selected = selectedIndex == index,
                                    onClick = { goToPage(index) },
                                    icon = icons[index],
                                    label = label,
                                )
                            }
                        }
                    }
                }
            },
        ) { _ ->
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxWidth(),
                beyondViewportPageCount = 1,
            ) { page ->
                when (page) {
                    0 -> HomePage(
                        activation = activation,
                        hookSeen = hookSeen,
                        hookCount = hookCount,
                        enabled = enabled,
                        granted = granted,
                        err = err,
                        blurEnabled = blurEnabled,
                        onEnabled = { v ->
                            enabled = v
                            apply(wrInt(Config.KEY_ENABLED, if (v) 1 else 0))
                        },
                        onGrant = {
                            grant {
                                apply(it)
                                checkTick++
                            }
                        },
                        onRecheck = { checkTick++ },
                        onOpenLsposed = {
                            openLsposedManager(this@MainActivity) { msg -> err = msg }
                        },
                        onRestartSystemUI = {
                            restartSystemUI {
                                apply(it)
                                // SystemUI 要过一两秒才重新起来，等它把钩子挂回去再测
                                activation = Activation.Checking
                                scope.launch {
                                    delay(2500)
                                    checkTick++
                                }
                            }
                        },
                    )

                    1 -> FeaturesPage(
                        enabled = enabled,
                        hookActive = activation == Activation.Active,
                        blurEnabled = blurEnabled,
                        onOpenPillFeature = {
                            startActivity(
                                Intent(this@MainActivity, PillFeatureActivity::class.java)
                            )
                        },
                        onOpenStatusBar = {
                            startActivity(
                                Intent(this@MainActivity, StatusBarActivity::class.java)
                            )
                        },
                        onOpenAnimFollow = {
                            startActivity(
                                Intent(this@MainActivity, AnimFollowActivity::class.java)
                            )
                        },
                    )

                    2 -> ThemePage(
                        themeMode = themeMode,
                        floatingNav = floatingNav,
                        blurEnabled = blurEnabled,
                        onThemeMode = onThemeMode,
                        onFloatingNav = onFloatingNav,
                        onBlur = onBlur,
                    )

                    else -> AboutPage(blurEnabled = blurEnabled)
                }
            }
        }
    }

    // ---------- 首页 ----------

    @Composable
    private fun HomePage(
        activation: Activation,
        hookSeen: Long,
        hookCount: Int,
        enabled: Boolean,
        granted: Boolean,
        err: String?,
        blurEnabled: Boolean,
        onEnabled: (Boolean) -> Unit,
        onGrant: () -> Unit,
        onRecheck: () -> Unit,
        onOpenLsposed: () -> Unit,
        onRestartSystemUI: () -> Unit,
    ) {
        PageScaffold(title = "HyperStatus", isBlurEnabled = blurEnabled) {
            item {
                val dark = isInDarkTheme()
                val active = activation == Activation.Active
                // 未激活（含没有写设置权限、无法确认的情况）统一用红色告警卡片
                val failed = activation == Activation.Inactive ||
                    activation == Activation.NoPermission
                val cardColor = when {
                    failed && !dark -> Color(0xFFFBE1E1)
                    failed && dark -> Color(0xFF3A1818)
                    active && !dark -> Color(0xFFDEFAE4)
                    active && dark -> Color(0xFF0D2B1F)
                    !dark -> Color(0xFFF0F1F2)
                    else -> Color(0xFF24262B)
                }
                val accent = when (activation) {
                    Activation.Active -> Color(0xFF3ACA68)
                    Activation.Inactive, Activation.NoPermission -> Color(0xFFE5484D)
                    else -> Color(0xFFB4BAC1)
                }
                val titleColor = if (dark) Color.White else Color(0xFF111111)
                val bodyColor = if (dark) {
                    Color.White.copy(alpha = 0.88f)
                } else {
                    Color(0xFF111111).copy(alpha = 0.72f)
                }
                val hintColor = if (dark) {
                    Color.White.copy(alpha = 0.7f)
                } else {
                    Color(0xFF111111).copy(alpha = 0.55f)
                }

                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(top = 12.dp, bottom = 12.dp)
                        .clip(RoundedCornerShape(22.dp)),
                    cornerRadius = 22.dp,
                    colors = CardDefaults.defaultColors(
                        color = cardColor,
                        contentColor = titleColor,
                    ),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(112.dp),
                    ) {
                        Column(
                            modifier = Modifier
                                .align(Alignment.TopStart)
                                .padding(start = 20.dp, top = 16.dp, end = 104.dp),
                        ) {
                            Text(
                                text = when (activation) {
                                    Activation.Checking -> "正在检测…"
                                    Activation.Active -> "模块已激活"
                                    else -> "模块未激活"
                                },
                                style = MiuixTheme.textStyles.title2,
                                fontWeight = FontWeight.Bold,
                                color = titleColor,
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = "版本：${BuildConfig.VERSION_NAME}",
                                style = MiuixTheme.textStyles.body2,
                                color = bodyColor,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = activationHint(activation, hookSeen, hookCount),
                                style = MiuixTheme.textStyles.footnote2,
                                color = hintColor,
                            )
                        }

                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .offset(x = 26.dp, y = 30.dp)
                                .size(108.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Canvas(modifier = Modifier.size(108.dp)) {
                                drawCircle(color = accent, style = Stroke(width = 10.dp.toPx()))
                                val w = size.width
                                val h = size.height
                                if (failed) {
                                    // 未激活：圆圈里画叉，替代对勾
                                    drawLine(
                                        color = accent,
                                        start = Offset(w * 0.38f, h * 0.38f),
                                        end = Offset(w * 0.62f, h * 0.62f),
                                        strokeWidth = 9.dp.toPx(),
                                        cap = StrokeCap.Round,
                                    )
                                    drawLine(
                                        color = accent,
                                        start = Offset(w * 0.62f, h * 0.38f),
                                        end = Offset(w * 0.38f, h * 0.62f),
                                        strokeWidth = 9.dp.toPx(),
                                        cap = StrokeCap.Round,
                                    )
                                } else {
                                    // 只把对勾底部折角磨圆：两条边保持直线，拐点用一小段圆弧过渡（两侧对称）
                                    val rho = w * 0.035f
                                    val path = Path().apply {
                                        moveTo(w * 0.30f, h * 0.52f)
                                        lineTo(w * 0.4144f, h * 0.6344f)
                                        arcTo(
                                            rect = Rect(
                                                left = w * 0.4391f - rho,
                                                top = h * 0.6096f - rho,
                                                right = w * 0.4391f + rho,
                                                bottom = h * 0.6096f + rho,
                                            ),
                                            startAngleDegrees = 134.97f,
                                            sweepAngleDegrees = -91.97f,
                                            forceMoveTo = false,
                                        )
                                        lineTo(w * 0.71f, h * 0.37f)
                                    }
                                    drawPath(
                                        path = path,
                                        color = accent,
                                        style = Stroke(
                                            width = 9.dp.toPx(),
                                            cap = StrokeCap.Round,
                                            join = StrokeJoin.Round,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item { SmallTitle(text = "状态") }
            item {
                Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                    val moduleActive = activation == Activation.Active
                    SwitchPreference(
                        checked = enabled,
                        onCheckedChange = onEnabled,
                        title = "启用模块",
                        // 模块没被注入时开关点不动，避免「看起来开了其实没生效」
                        enabled = moduleActive,
                        summary = when {
                            !moduleActive -> "模块未激活，开关不可用"
                            !enabled -> "已关闭"
                            else -> "已开启，正在生效"
                        },
                    )
                    if (!granted) {
                        BasicComponent(
                            title = "授予写入设置权限",
                            summary = "没有这个权限，设置存不下来，也检测不了激活状态",
                            onClick = onGrant,
                        )
                    }
                    if (err != null) {
                        BasicComponent(title = "提示", summary = err)
                    }
                }
            }

            item { SmallTitle(text = "模块") }
            item {
                Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                    ArrowPreference(
                        title = "打开 LSPosed",
                        summary = "在模块页启用并勾选「系统界面」作用域",
                        onClick = onOpenLsposed,
                    )
                    ArrowPreference(
                        title = "重新检测激活状态",
                        summary = "在 LSPosed 里改过配置后点这里复查",
                        onClick = onRecheck,
                    )
                    ArrowPreference(
                        title = "重启系统界面",
                        summary = "改完设置后让它立即生效",
                        onClick = onRestartSystemUI,
                    )
                }
            }
        }
    }

    // ---------- 功能 ----------

    @Composable
    private fun FeaturesPage(
        enabled: Boolean,
        hookActive: Boolean,
        blurEnabled: Boolean,
        onOpenPillFeature: () -> Unit,
        onOpenStatusBar: () -> Unit,
        onOpenAnimFollow: () -> Unit,
    ) {
        PageScaffold(title = "功能", isBlurEnabled = blurEnabled) {
            item { SmallTitle(text = "模块功能") }
            item {
                Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                    ArrowPreference(
                        title = "小横条功能",
                        summary = when {
                            !enabled -> "模块总开关已关闭，设置暂不生效"
                            !hookActive -> "模块未激活，设置暂不生效"
                            enabled -> "桌面已隐藏"
                            else -> "桌面未隐藏"
                        },
                        onClick = onOpenPillFeature,
                        enabled = enabled,
                    )
                    ArrowPreference(
                        title = "状态栏图标功能",
                        summary = when {
                            !enabled -> "模块总开关已关闭，设置暂不生效"
                            hookActive -> "控制状态栏图标的显示与隐藏"
                            else -> "模块未激活，设置暂不生效"
                        },
                        onClick = onOpenStatusBar,
                        enabled = enabled,
                    )
                    ArrowPreference(
                        title = "状态栏跟随动画",
                        summary = when {
                            !enabled -> "模块总开关已关闭，设置暂不生效"
                            hookActive -> "开/关应用时状态栏与小横条跟随卡片"
                            else -> "模块未激活，设置暂不生效"
                        },
                        onClick = onOpenAnimFollow,
                        enabled = enabled,
                    )
                }
            }
        }
    }

    // ---------- 主题 ----------

    @Composable
    private fun ThemePage(
        themeMode: Int,
        floatingNav: Boolean,
        blurEnabled: Boolean,
        onThemeMode: (Int) -> Unit,
        onFloatingNav: (Boolean) -> Unit,
        onBlur: (Boolean) -> Unit,
    ) {
        PageScaffold(title = "主题", isBlurEnabled = blurEnabled) {
            item {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(top = 12.dp, bottom = 12.dp)
                ) {
                    Column {
                        var expanded by remember { mutableStateOf(false) }
                        val currentIndex = themeMode.coerceIn(0, UiPrefs.MODES.lastIndex)

                        OverlayDropdownPreference(
                            title = "主题模式",
                            summary = UiPrefs.MODE_LABELS[currentIndex],
                            items = UiPrefs.MODE_LABELS,
                            selectedIndex = currentIndex,
                            onSelectedIndexChange = { onThemeMode(it) },
                            onExpandedChange = { expanded = it },
                        )

                        SwitchPreference(
                            title = "悬浮导航栏",
                            summary = "使用悬浮样式的底部导航栏",
                            checked = floatingNav,
                            onCheckedChange = onFloatingNav,
                        )

                        SwitchPreference(
                            title = "背景模糊",
                            summary = "顶栏和导航栏的渐进模糊背景",
                            checked = blurEnabled,
                            onCheckedChange = onBlur,
                        )
                    }
                }
            }
        }
    }

    // ---------- 关于 ----------

    @Composable
    private fun AboutPage(blurEnabled: Boolean) {
        val cs = MiuixTheme.colorScheme
        PageScaffold(
            title = "关于",
            isBlurEnabled = blurEnabled,
            extraBottomPadding = 150.dp,
            topGlow = cs.primary,
        ) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val appIcon = remember {
                            runCatching {
                                packageManager.getApplicationIcon(packageName)
                                    .toBitmap(144, 144)
                                    .asImageBitmap()
                            }.getOrNull()
                        }
                        if (appIcon != null) {
                            Icon(
                                bitmap = appIcon,
                                contentDescription = null,
                                modifier = Modifier.size(64.dp),
                                tint = Color.Unspecified,
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(64.dp)
                                    .clip(CircleShape)
                                    .background(cs.surface.copy(alpha = 0.6f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = MiuixIcons.Symbol.Info.toImageVector(),
                                    contentDescription = null,
                                    modifier = Modifier.size(34.dp),
                                    tint = cs.primary,
                                )
                            }
                        }
                        Spacer(Modifier.width(16.dp))
                        Column {
                            Text(
                                text = "HyperStatus",
                                style = MiuixTheme.textStyles.title2,
                                fontWeight = FontWeight.Bold,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "v${BuildConfig.VERSION_NAME} · 状态栏界面美化 · LSPosed 模块",
                                style = MiuixTheme.textStyles.footnote1,
                                color = cs.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            }

            item { SmallTitle(text = "模块") }
            item {
                Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                    AboutRow("版本", BuildConfig.VERSION_NAME)
                    AboutRow("界面框架", "Miuix 0.9.5-rc05")
                    AboutRow("作用域", "com.android.systemui")
                }
            }

            item { SmallTitle(text = "关于") }
            item {
                Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                    BasicComponent(
                        title = "项目仓库",
                        summary = "GitHub · Yinqiu100102/HyperStatus",
                        onClick = {
                            openUrl("https://github.com/Yinqiu100102/HyperStatus")
                        },
                    )
                    BasicComponent(
                        title = "反馈与建议",
                        summary = "https://www.coolapk.com/u/35129774",
                        onClick = { openUrl("https://www.coolapk.com/u/35129774") },
                    )
                }
            }

            item { SmallTitle(text = "致谢") }
            item {
                Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                    BasicComponent(
                        title = "Miuix",
                        summary = "https://github.com/compose-miuix-ui/miuix",
                        onClick = {
                            openUrl("https://github.com/compose-miuix-ui/miuix")
                        },
                    )
                }
            }
        }
    }

    /** 用系统浏览器打开链接；失败时不弹任何东西，静默忽略 */
    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        } catch (_: Throwable) {
        }
    }

    @Composable
    private fun AboutRow(title: String, value: String) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = title, style = MiuixTheme.textStyles.main)
            Spacer(Modifier.weight(1f))
            Text(
                text = value,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

/**
 * 模块在 SystemUI 里的真实状态。
 *
 * 注意它和 `hidepill_enabled`（用户的功能开关）是两回事：
 * 用户把开关打开，模块没被 LSPosed 注入时依然是 [Inactive]。
 */
private enum class Activation { Checking, Active, Inactive, NoPermission }

private fun activationHint(
    activation: Activation,
    lastSeen: Long,
    hookCount: Int,
): String = when (activation) {
    Activation.Checking -> "正在确认 LSPosed 是否已注入系统界面…"
    Activation.Active ->
        if (hookCount > 0) {
            "LSPosed · 已注入系统界面（$hookCount 个钩子）"
        } else {
            "LSPosed · 已注入，但钩子一个都没挂上"
        }

    Activation.NoPermission -> "缺少写入设置权限，无法检测激活状态"
    Activation.Inactive ->
        if (lastSeen > 0) {
            "上次生效 ${agoText(lastSeen)} · 改动后请重启系统界面"
        } else {
            "请在 LSPosed 中启用模块并重启系统界面"
        }
}

private fun agoText(ts: Long): String {
    val d = (System.currentTimeMillis() - ts).coerceAtLeast(0L)
    return when {
        d < 60_000L -> "刚刚"
        d < 3_600_000L -> "${d / 60_000L} 分钟前"
        d < 86_400_000L -> "${d / 3_600_000L} 小时前"
        else -> "${d / 86_400_000L} 天前"
    }
}
