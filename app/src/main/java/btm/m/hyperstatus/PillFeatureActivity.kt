package btm.m.hyperstatus

import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import btm.m.hyperstatus.ui.util.PageScaffold
import btm.m.hyperstatus.ui.util.ApplySystemBars
import btm.m.hyperstatus.ui.util.isInDarkTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.preference.SliderPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/**
 * 小横条功能：开关 + 渐变时长。
 *
 * 生效范围（哪些包名隐藏横条）目前固定由 Settings.Global 的 hidepill_pkgs 决定，
 * 这一页不提供名单编辑，所以不再读它。
 */
class PillFeatureActivity : ComponentActivity() {

    private lateinit var ui: UiPrefs
    private val resumeTick = mutableIntStateOf(0)

    override fun onResume() {
        super.onResume()
        resumeTick.intValue++
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ui = UiPrefs(this)

        setContent {
            val controller = remember { ThemeController(UiPrefs.modeOf(ui.themeMode)) }
            MiuixTheme(controller = controller) {
                ApplySystemBars(isInDarkTheme())
                PillFeatureScreen()
            }
        }
    }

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

    @Composable
    private fun PillFeatureScreen() {
        var enabled by remember { mutableStateOf(rdInt(Config.KEY_PILL_ENABLED, 0) != 0) }
        var navFollow by remember { mutableStateOf(rdInt(Config.KEY_NAV_FOLLOW, 0) != 0) }
        var fade by remember {
            mutableIntStateOf(
                rdInt(Config.KEY_FADE, Config.DEFAULT_FADE).coerceIn(0, Config.MAX_FADE),
            )
        }
        var err by remember { mutableStateOf<String?>(null) }
        // 模块没被注入时，这一页的开关同样不会生效，得说清楚
        var hookActive by remember { mutableStateOf<Boolean?>(null) }
        // 首页「启用模块」总开关关闭时，这一页也要和「状态栏功能」页一样整体置灰
        var moduleEnabled by remember { mutableStateOf(rdInt(Config.KEY_ENABLED, 1) != 0) }

        LaunchedEffect(resumeTick.intValue) {
            moduleEnabled = rdInt(Config.KEY_ENABLED, 1) != 0
            navFollow = rdInt(Config.KEY_NAV_FOLLOW, 0) != 0
            hookActive = withContext(Dispatchers.IO) {
                HookStatus.probe(this@PillFeatureActivity, 1200L) == HookStatus.ACTIVE
            }
        }

        PageScaffold(
            title = "小横条功能",
            isBlurEnabled = ui.blurEnabled,
            onBack = { finish() },
        ) {
            // 只有「模块未激活」这一种提示，和「状态栏功能」页保持一致；
            // 总开关关闭时不额外弹卡片，靠开关置灰 + 副标题说明。
            if (hookActive == false) {
                item {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(top = 12.dp)
                    ) {
                        BasicComponent(
                            title = "模块未激活",
                            summary = "在 LSPosed 里启用模块并重启系统界面后，这里的设置才会生效",
                        )
                    }
                }
            }

            item { SmallTitle(text = "桌面小横条") }
            item {
                val active = hookActive != false && moduleEnabled
                // 功能开关关掉后，渐变时长也没有意义，一并置灰
                val detailEnabled = active && enabled
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp)
                ) {
                    SwitchPreference(
                        checked = enabled,
                        onCheckedChange = { v ->
                            enabled = v
                            err = wrInt(Config.KEY_PILL_ENABLED, if (v) 1 else 0)
                        },
                        title = "桌面隐藏小横条",
                        enabled = active,
                        summary = when {
                            !moduleEnabled -> "模块总开关已关闭，设置暂不生效"
                            !active -> "模块未激活，开关不可用"
                            enabled -> "已启用，进入应用后自动恢复"
                            else -> "已关闭，横条始终显示"
                        },
                    )
                    if (enabled) {
                        SliderPreference(
                            value = fade.toFloat(),
                            onValueChange = { fade = it.toInt().coerceIn(0, Config.MAX_FADE) },
                            onValueChangeFinished = { err = wrInt(Config.KEY_FADE, fade) },
                            title = "透明度渐变时长",
                            enabled = detailEnabled,
                            summary = when {
                                !moduleEnabled -> "模块总开关已关闭，设置暂不生效"
                                !active -> "模块未激活，设置不可用"
                                fade == 0 -> "已关闭，立即切换"
                                else -> "已启用，淡入淡出 ${fade}ms"
                            },
                            valueText = "$fade ms",
                            valueRange = 0f..Config.MAX_FADE.toFloat(),
                        )
                    }
                }
            }

            item { SmallTitle(text = "小横条跟随") }
            item {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp)
                ) {
                    SwitchPreference(
                        checked = navFollow,
                        onCheckedChange = { v ->
                            navFollow = v
                            err = wrInt(Config.KEY_NAV_FOLLOW, if (v) 1 else 0)
                        },
                        title = "小横条跟随应用动画（实验）",
                        enabled = hookActive != false && moduleEnabled,
                        summary = when {
                            !moduleEnabled -> "模块总开关已关闭，设置暂不生效"
                            hookActive == false -> "模块未激活，开关不可用"
                            navFollow -> "已启用，开关应用时小横条跟随卡片动画"
                            else -> "已关闭，小横条固定在屏幕底部"
                        },
                    )
                }
            }

            item { SmallTitle(text = "其他") }
            item {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp)
                ) {
                    BasicComponent(
                        title = "恢复默认",
                        summary = "关闭小横条隐藏与小横条跟随，并把渐变时长恢复为默认",
                        onClick = {
                            enabled = false
                            navFollow = false
                            fade = Config.DEFAULT_FADE
                            var e = wrInt(Config.KEY_PILL_ENABLED, 0)
                            if (e == null) e = wrInt(Config.KEY_FADE, Config.DEFAULT_FADE)
                            if (e == null) e = wrInt(Config.KEY_NAV_FOLLOW, 0)
                            err = e ?: "已恢复默认"
                        },
                    )
                }
            }

            if (err != null) {
                item {
                    Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                        BasicComponent(title = "提示", summary = err!!)
                    }
                }
            }
        }
    }
}
