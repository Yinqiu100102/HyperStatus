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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import btm.m.hyperstatus.ui.component.PagerNavigationSpringSpec
import btm.m.hyperstatus.ui.util.PageScaffold
import btm.m.hyperstatus.ui.util.isInDarkTheme
import btm.m.hyperstatus.ui.util.rememberBlurBackdrop
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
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
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.preference.WindowDropdownPreference
import top.yukonga.miuix.kmp.symbol.toImageVector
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

    private fun rdStr(key: String): String? = try {
        Settings.Global.getString(contentResolver, key)
    } catch (t: Throwable) {
        null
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
        var pkgsText by remember {
            mutableStateOf(rdStr(Config.KEY_PKGS)?.takeIf { it.isNotBlank() } ?: Config.DEFAULT_PKGS)
        }
        var err by remember { mutableStateOf<String?>(null) }
        var granted by remember { mutableStateOf(hasGrant()) }
        var autoGranted by remember { mutableStateOf(false) }

        LaunchedEffect(refreshTick.intValue) {
            pkgsText = rdStr(Config.KEY_PKGS)?.takeIf { it.isNotBlank() } ?: Config.DEFAULT_PKGS
            granted = hasGrant()
            enabled = rdInt(Config.KEY_ENABLED, 1) != 0
        }

        val selected = PkgRules.rememberSelected(pkgsText)

        fun apply(e: String?) {
            err = e
            granted = hasGrant()
        }

        LaunchedEffect(Unit) {
            if (!hasGrant() && !autoGranted) {
                autoGranted = true
                grant { apply(it) }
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
                        enabled = enabled,
                        granted = granted,
                        err = err,
                        selectedCount = selected.size,
                        blurEnabled = blurEnabled,
                        onEnabled = { v ->
                            enabled = v
                            apply(wrInt(Config.KEY_ENABLED, if (v) 1 else 0))
                        },
                        onGrant = { grant { apply(it) } },
                        onRestartSystemUI = { restartSystemUI { apply(it) } },
                    )

                    1 -> FeaturesPage(
                        enabled = enabled,
                        blurEnabled = blurEnabled,
                        onOpenPillFeature = {
                            startActivity(
                                Intent(this@MainActivity, PillFeatureActivity::class.java)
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
        enabled: Boolean,
        granted: Boolean,
        err: String?,
        selectedCount: Int,
        blurEnabled: Boolean,
        onEnabled: (Boolean) -> Unit,
        onGrant: () -> Unit,
        onRestartSystemUI: () -> Unit,
    ) {
        PageScaffold(title = "HyperStatus", isBlurEnabled = blurEnabled) {
            item {
                val dark = isInDarkTheme()
                val cardColor = when {
                    enabled && !dark -> Color(0xFFDEFAE4)
                    enabled && dark -> Color(0xFF0D2B1F)
                    !enabled && !dark -> Color(0xFFF0F1F2)
                    else -> Color(0xFF24262B)
                }
                val accent = if (enabled) Color(0xFF3ACA68) else Color(0xFF9AA0A6)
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
                                text = if (enabled) "模块已激活" else "模块未激活",
                                style = MiuixTheme.textStyles.title2,
                                fontWeight = FontWeight.Bold,
                                color = titleColor,
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = "版本：0.1.0-rc1",
                                style = MiuixTheme.textStyles.body2,
                                color = bodyColor,
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = if (enabled) {
                                    "LSPosed · ${if (enabled) "已启用" else "已停用"}"
                                } else {
                                    "请在 LSPosed 中启用并重启系统界面"
                                },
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
                                val path = Path().apply {
                                    moveTo(w * 0.30f, h * 0.52f)
                                    lineTo(w * 0.44f, h * 0.66f)
                                    lineTo(w * 0.71f, h * 0.37f)
                                }
                                drawPath(
                                    path = path,
                                    color = accent,
                                    style = Stroke(width = 9.dp.toPx(), cap = StrokeCap.Round),
                                )
                            }
                        }
                    }
                }
            }

            item { SmallTitle(text = "状态") }
            item {
                Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                    SwitchPreference(
                        checked = enabled,
                        onCheckedChange = onEnabled,
                        title = "启用模块",
                        summary = if (enabled) "已生效" else "已关闭",
                    )
                    if (err != null) {
                        BasicComponent(title = "提示", summary = err)
                    }
                }
            }

            item { SmallTitle(text = "模块") }
            item {
                Card(modifier = Modifier.padding(horizontal = 12.dp)) {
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
        blurEnabled: Boolean,
        onOpenPillFeature: () -> Unit,
    ) {
        PageScaffold(title = "功能", isBlurEnabled = blurEnabled) {
            item { SmallTitle(text = "模块功能") }
            item {
                Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                    ArrowPreference(
                        title = "小横条功能",
                        summary = if (enabled) "桌面已隐藏" else "桌面未隐藏",
                        onClick = onOpenPillFeature,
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

                        WindowDropdownPreference(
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
                                text = "v0.1.0-rc1 · LSPosed 模块",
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
                    AboutRow("版本", "0.1.0-rc1")
                    AboutRow("界面框架", "Miuix 0.9.5-rc05")
                    AboutRow("作用域", "com.android.systemui")
                }
            }

            item { SmallTitle(text = "关于") }
            item {
                Card(modifier = Modifier.padding(horizontal = 12.dp)) {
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
