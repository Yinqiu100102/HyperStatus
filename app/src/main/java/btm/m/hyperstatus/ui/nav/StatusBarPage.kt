package btm.m.hyperstatus.ui.nav

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import top.yukonga.miuix.kmp.preference.SwitchPreference
import btm.m.hyperstatus.ui.util.PageScaffold

private data class SbIcon(val slot: String, val label: String, val summary: String)

private val SbIcons = listOf(
    SbIcon("battery", "电池", "电量与充电状态"),
    SbIcon("wifi", "Wi-Fi", "无线网络信号"),
    SbIcon("mobile", "移动网络", "运营商信号"),
    SbIcon("bluetooth", "蓝牙", "蓝牙连接状态"),
    SbIcon("alarm_clock", "闹钟", "闹钟提醒"),
    SbIcon("volume", "静音/振动", "声音模式"),
    SbIcon("zen", "勿扰模式", "勿扰状态"),
    SbIcon("location", "定位", "正在使用定位"),
    SbIcon("headset", "耳机", "耳机连接"),
    SbIcon("airplane", "飞行模式", "飞行模式状态"),
    SbIcon("vpn", "VPN", "VPN 连接状态"),
    SbIcon("nfc", "NFC", "系统限制，只在控制中心显示"),
)

/**
 * 状态栏功能页。
 *
 * 从 StatusBarActivity 抽出来，供 NavDisplay 使用；设置读写统一走 [SettingsIO]。
 */
@Composable
fun StatusBarPage(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val ui = remember { UiPrefs(ctx) }

    var hidden by remember {
        mutableStateOf(SettingsIO.parseHidden(SettingsIO.rdStr(ctx, Config.KEY_SB_HIDDEN)))
    }
    var qsOnly by remember { mutableStateOf(SettingsIO.rdInt(ctx, Config.KEY_SB_QS_ONLY, 0) != 0) }
    var enabled by remember { mutableStateOf(SettingsIO.rdInt(ctx, Config.KEY_SB_ENABLED, 0) != 0) }
    var follow by remember { mutableStateOf(SettingsIO.rdInt(ctx, Config.KEY_FOLLOW, 0) != 0) }
    var moduleEnabled by remember {
        mutableStateOf(SettingsIO.rdInt(ctx, Config.KEY_ENABLED, 1) != 0)
    }
    var err by remember { mutableStateOf<String?>(null) }
    var hookActive by remember { mutableStateOf<Boolean?>(null) }

    LaunchedEffect(Unit) {
        hidden = SettingsIO.parseHidden(SettingsIO.rdStr(ctx, Config.KEY_SB_HIDDEN))
        qsOnly = SettingsIO.rdInt(ctx, Config.KEY_SB_QS_ONLY, 0) != 0
        enabled = SettingsIO.rdInt(ctx, Config.KEY_SB_ENABLED, 0) != 0
        follow = SettingsIO.rdInt(ctx, Config.KEY_FOLLOW, 0) != 0
        moduleEnabled = SettingsIO.rdInt(ctx, Config.KEY_ENABLED, 1) != 0
        hookActive = withContext(Dispatchers.IO) {
            HookStatus.probe(ctx, 1200L) == HookStatus.ACTIVE
        }
    }

    PageScaffold(
        title = "状态栏功能",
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

        item { SmallTitle(text = "状态栏跟随") }
        item {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp)
            ) {
                SwitchPreference(
                    checked = follow,
                    onCheckedChange = { v ->
                        follow = v
                        err = SettingsIO.wrInt(ctx, Config.KEY_FOLLOW, if (v) 1 else 0)
                    },
                    title = "状态栏跟随应用动画",
                    enabled = hookActive != false && moduleEnabled,
                    summary = when {
                        !moduleEnabled -> "模块总开关已关闭，设置暂不生效"
                        !follow -> "已关闭，状态栏固定在屏幕顶部"
                        else -> "已启用，开关应用时状态栏跟随窗口动画"
                    },
                )
            }
        }

        item { SmallTitle(text = "状态栏图标隐藏") }
        item {
            Card(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .padding(bottom = 12.dp)
            ) {
                SwitchPreference(
                    checked = enabled,
                    onCheckedChange = { v ->
                        enabled = v
                        err = SettingsIO.wrInt(ctx, Config.KEY_SB_ENABLED, if (v) 1 else 0)
                    },
                    title = "状态栏图标隐藏",
                    enabled = hookActive != false && moduleEnabled,
                    summary = when {
                        !moduleEnabled -> "模块总开关已关闭，设置暂不生效"
                        enabled -> "已启用，下面的图标开关生效"
                        else -> "已关闭，所有图标恢复显示"
                    },
                )
            }
        }

        if (enabled) {
            item {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp)
                ) {
                    SbIcons.forEach { icon ->
                        SwitchPreference(
                            checked = icon.slot in hidden,
                            onCheckedChange = { hide ->
                                hidden = if (hide) hidden + icon.slot else hidden - icon.slot
                                err = SettingsIO.wrStr(
                                    ctx, Config.KEY_SB_HIDDEN, hidden.joinToString(","),
                                )
                            },
                            title = icon.label,
                            enabled = hookActive != false && moduleEnabled,
                            summary = when {
                                icon.slot !in hidden -> icon.summary
                                icon.slot == "nfc" -> "已隐藏，控制中心里也不再显示"
                                else -> "已隐藏"
                            },
                        )
                    }
                }
            }
            item {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp)
                ) {
                    SwitchPreference(
                        checked = qsOnly,
                        onCheckedChange = { v ->
                            qsOnly = v
                            err = SettingsIO.wrInt(ctx, Config.KEY_SB_QS_ONLY, if (v) 1 else 0)
                        },
                        title = "仅在控制中心显示",
                        enabled = hookActive != false && moduleEnabled,
                        summary = if (qsOnly) {
                            "被关闭的图标只在状态栏隐藏，下拉控制中心仍能看到"
                        } else {
                            "被关闭的图标在状态栏和控制中心都不显示"
                        },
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
                    summary = "清空本页设置，并撤掉写入状态栏与控制中心的全部屏蔽项",
                    onClick = {
                        hidden = emptySet()
                        qsOnly = false
                        enabled = false
                        follow = false
                        var e = SettingsIO.wrStr(ctx, Config.KEY_SB_HIDDEN, "")
                        if (e == null) e = SettingsIO.wrInt(ctx, Config.KEY_SB_QS_ONLY, 0)
                        if (e == null) e = SettingsIO.wrInt(ctx, Config.KEY_SB_ENABLED, 0)
                        if (e == null) e = SettingsIO.wrInt(ctx, Config.KEY_FOLLOW, 0)
                        if (e == null) {
                            e = SettingsIO.wrLong(ctx, Config.KEY_SB_RESET, System.currentTimeMillis())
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
