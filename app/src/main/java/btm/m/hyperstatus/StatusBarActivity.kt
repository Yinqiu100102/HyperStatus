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
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/**
 * 状态栏：逐个控制图标的显示/隐藏；「仅在控制中心显示」只作用于被关闭的图标。
 */
class StatusBarActivity : ComponentActivity() {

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
                StatusBarScreen()
            }
        }
    }

    private fun rdStr(key: String): String? = try {
        Settings.Global.getString(contentResolver, key)
    } catch (t: Throwable) {
        null
    }

    private fun rdInt(key: String, def: Int): Int = try {
        Settings.Global.getInt(contentResolver, key, def)
    } catch (t: Throwable) {
        def
    }

    private fun wrStr(key: String, value: String): String? = try {
        Settings.Global.putString(contentResolver, key, value)
        if (Settings.Global.getString(contentResolver, key) != value) "写入被拒绝" else null
    } catch (t: Throwable) {
        "写入失败：${t.javaClass.simpleName}"
    }

    private fun wrLong(key: String, value: Long): String? = try {
        Settings.Global.putLong(contentResolver, key, value)
        null
    } catch (t: Throwable) {
        "写入失败：${t.javaClass.simpleName}"
    }

    private fun wrInt(key: String, value: Int): String? = try {
        Settings.Global.putInt(contentResolver, key, value)
        if (Settings.Global.getInt(contentResolver, key, Int.MIN_VALUE) != value) "写入被拒绝" else null
    } catch (t: Throwable) {
        "写入失败：${t.javaClass.simpleName}"
    }

    private fun parseHidden(raw: String?): Set<String> =
        (raw ?: "").split(Regex("[,\\s]+")).map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    @Composable
    private fun StatusBarScreen() {
        var hidden by remember { mutableStateOf(parseHidden(rdStr(Config.KEY_SB_HIDDEN))) }
        var qsOnly by remember { mutableStateOf(rdInt(Config.KEY_SB_QS_ONLY, 0) != 0) }
        var enabled by remember { mutableStateOf(rdInt(Config.KEY_SB_ENABLED, 0) != 0) }
        var follow by remember { mutableStateOf(rdInt(Config.KEY_FOLLOW, 0) != 0) }
        var hookActive by remember { mutableStateOf<Boolean?>(null) }
        var moduleEnabled by remember { mutableStateOf(rdInt(Config.KEY_ENABLED, 1) != 0) }
        var err by remember { mutableStateOf<String?>(null) }

        LaunchedEffect(resumeTick.intValue) {
            hidden = parseHidden(rdStr(Config.KEY_SB_HIDDEN))
            qsOnly = rdInt(Config.KEY_SB_QS_ONLY, 0) != 0
            enabled = rdInt(Config.KEY_SB_ENABLED, 0) != 0
            follow = rdInt(Config.KEY_FOLLOW, 0) != 0
            moduleEnabled = rdInt(Config.KEY_ENABLED, 1) != 0
            hookActive = withContext(Dispatchers.IO) {
                HookStatus.probe(this@StatusBarActivity, 1200L) == HookStatus.ACTIVE
            }
        }

        PageScaffold(
            title = "状态栏功能",
            isBlurEnabled = ui.blurEnabled,
            onBack = { finish() },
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
                            err = wrInt(Config.KEY_FOLLOW, if (v) 1 else 0)
                        },
                        title = "状态栏跟随应用动画（实验）",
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
                            err = wrInt(Config.KEY_SB_ENABLED, if (v) 1 else 0)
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
                                    err = wrStr(Config.KEY_SB_HIDDEN, hidden.joinToString(","))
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
                                err = wrInt(Config.KEY_SB_QS_ONLY, if (v) 1 else 0)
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
                            enabled = true
                            var e = wrStr(Config.KEY_SB_HIDDEN, "")
                            if (e == null) e = wrInt(Config.KEY_SB_QS_ONLY, 0)
                            if (e == null) e = wrInt(Config.KEY_SB_ENABLED, 0)
                            if (e == null) {
                                e = wrLong(Config.KEY_SB_RESET, System.currentTimeMillis())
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

    private data class SbIcon(val slot: String, val label: String, val summary: String)

    private companion object {
        val SbIcons = listOf(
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
    }
}
