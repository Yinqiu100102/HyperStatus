package btm.m.hyperstatus.ui.nav

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import btm.m.hyperstatus.Config
import btm.m.hyperstatus.HookStatus
import btm.m.hyperstatus.UiPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.preference.SliderPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import btm.m.hyperstatus.ui.util.PageScaffold

/**
 * 小横条功能页。
 *
 * 从原来的 PillFeatureActivity 抽出来，供 NavDisplay 使用；
 * 设置读写统一走 [SettingsIO]，页面本身不再持有 Activity。
 */
@Composable
fun PillFeaturePage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val ui = remember { UiPrefs(ctx) }

    var enabled by remember { mutableStateOf(SettingsIO.rdInt(ctx, Config.KEY_PILL_ENABLED, 0) != 0) }
    var fade by remember {
        mutableIntStateOf(
            SettingsIO.rdInt(ctx, Config.KEY_FADE, Config.DEFAULT_FADE)
                .coerceIn(0, Config.MAX_FADE),
        )
    }
    var moduleEnabled by remember { mutableStateOf(SettingsIO.rdInt(ctx, Config.KEY_ENABLED, 1) != 0) }
    var err by remember { mutableStateOf<String?>(null) }
    var hookActive by remember { mutableStateOf<Boolean?>(null) }

    LaunchedEffect(Unit) {
        moduleEnabled = SettingsIO.rdInt(ctx, Config.KEY_ENABLED, 1) != 0
        hookActive = withContext(Dispatchers.IO) {
            HookStatus.probe(ctx, 1200L) == HookStatus.ACTIVE
        }
    }

    PageScaffold(
        title = "小横条功能",
        isBlurEnabled = ui.blurEnabled,
        onBack = onBack,
    ) {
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
                        err = SettingsIO.wrInt(ctx, Config.KEY_PILL_ENABLED, if (v) 1 else 0)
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
                        onValueChangeFinished = {
                            err = SettingsIO.wrInt(ctx, Config.KEY_FADE, fade)
                        },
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

        item { SmallTitle(text = "其他") }
        item {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp)
            ) {
                BasicComponent(
                    title = "恢复默认",
                    summary = "关闭小横条隐藏，并把渐变时长恢复为默认",
                    onClick = {
                        enabled = false
                        fade = Config.DEFAULT_FADE
                        var e = SettingsIO.wrInt(ctx, Config.KEY_PILL_ENABLED, 0)
                        if (e == null) {
                            e = SettingsIO.wrInt(ctx, Config.KEY_FADE, Config.DEFAULT_FADE)
                        }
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
