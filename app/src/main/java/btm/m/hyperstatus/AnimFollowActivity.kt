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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.preference.SliderPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/**
 * 状态栏跟随应用卡片动画。
 *
 * 澎湃 3.0.306 是系统自己把状态栏窗口挂进应用启动/关闭动画里的
 * （StatusBarTransitionAnimatorController.getOpeningWindowSyncView），
 * 4.0 那条链路没了，所以这里由模块补：每帧读应用卡片矩形，把状态栏窗口根 View
 * 和小横条一起做缩放/位移。
 */
class AnimFollowActivity : ComponentActivity() {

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
                AnimFollowScreen()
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

    private fun wrInt(key: String, value: Int): String? = try {
        Settings.Global.putInt(contentResolver, key, value)
        if (Settings.Global.getInt(contentResolver, key, Int.MIN_VALUE) != value) {
            "写入被拒绝"
        } else null
    } catch (t: Throwable) {
        "写入失败：${t.javaClass.simpleName}"
    }

    @Composable
    private fun AnimFollowScreen() {
        var enabled by remember { mutableStateOf(rdInt(Config.KEY_AF_ENABLED, 0) != 0) }
        var alpha by remember {
            mutableIntStateOf(
                rdInt(Config.KEY_HBF_ALPHA, Config.DEFAULT_HBF_ALPHA).coerceIn(0, 100)
            )
        }
        var skipRecents by remember {
            mutableStateOf(rdInt(Config.KEY_HBF_SKIP_RECENTS, 1) != 0)
        }
        var moduleEnabled by remember { mutableStateOf(rdInt(Config.KEY_ENABLED, 1) != 0) }
        var hookActive by remember { mutableStateOf<Boolean?>(null) }
        var diag by remember { mutableStateOf<String?>(rdStr(Config.KEY_AF_DIAG)) }
        var err by remember { mutableStateOf<String?>(null) }

        LaunchedEffect(resumeTick.intValue) {
            enabled = rdInt(Config.KEY_AF_ENABLED, 0) != 0
            alpha = rdInt(Config.KEY_HBF_ALPHA, Config.DEFAULT_HBF_ALPHA).coerceIn(0, 100)
            skipRecents = rdInt(Config.KEY_HBF_SKIP_RECENTS, 1) != 0
            moduleEnabled = rdInt(Config.KEY_ENABLED, 1) != 0
            diag = rdStr(Config.KEY_AF_DIAG)
            hookActive = withContext(Dispatchers.IO) {
                HookStatus.probe(this@AnimFollowActivity, 1200L) == HookStatus.ACTIVE
            }
        }

        PageScaffold(
            title = "状态栏跟随动画",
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

            item { SmallTitle(text = "跟随应用卡片") }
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
                            err = wrInt(Config.KEY_AF_ENABLED, if (v) 1 else 0)
                        },
                        title = "跟随应用卡片动画",
                        enabled = hookActive != false && moduleEnabled,
                        summary = when {
                            !moduleEnabled -> "模块总开关已关闭，设置暂不生效"
                            !enabled -> "已关闭。3.0.306 系统自带跟随，4.0 没跟随才需要打开"
                            else -> "开/关应用时，状态栏和小横条跟着卡片缩放位移"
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
                        SliderPreference(
                            value = alpha.toFloat(),
                            onValueChange = { alpha = it.toInt().coerceIn(0, 100) },
                            onValueChangeFinished = { err = wrInt(Config.KEY_HBF_ALPHA, alpha) },
                            title = "跟随时不透明度",
                            enabled = hookActive != false && moduleEnabled,
                            summary = when {
                                alpha == 100 -> "跟随期间状态栏完全不透明"
                                alpha == 0 -> "跟随期间状态栏完全透明（看不见）"
                                else -> "跟随期间状态栏保持 $alpha% 不透明度"
                            },
                            valueText = "$alpha%",
                            valueRange = 0f..100f,
                        )
                        SwitchPreference(
                            checked = skipRecents,
                            onCheckedChange = { v ->
                                skipRecents = v
                                err = wrInt(Config.KEY_HBF_SKIP_RECENTS, if (v) 1 else 0)
                            },
                            title = "最近任务不做跟随",
                            enabled = hookActive != false && moduleEnabled,
                            summary = if (skipRecents) {
                                "进/出最近任务时不动状态栏，避免卡片上带出状态栏图标"
                            } else {
                                "最近任务也跟随（可能出现卡片带上状态栏的问题）"
                            },
                        )
                    }
                }
            }

            item { SmallTitle(text = "自检") }
            item {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp)
                ) {
                    BasicComponent(
                        title = "状态栏跟随自检（模块 ${BuildConfig.VERSION_NAME}）",
                        summary = diag
                            ?: "还没收到 system_server 上报：要把作用域加上「系统服务 / android」，"
                            + "然后重启手机（system_server 只能重启才注入）",
                    )
                }
            }

            item {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp)
                ) {
                    BasicComponent(
                        title = "自检怎么读",
                        summary = "hook=1 表示 Transition 钩子挂上了；start 是重挂状态栏的次数；"
                            + "restore 是挂回原处的次数；fail 是失败次数，err 会写失败原因"
                            + "（no-sb 没拿到状态栏 surface、no-app 没拿到应用 leash、no-info 没拿到 TransitionInfo）。",
                    )
                }
            }

            item {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp)
                ) {
                    BasicComponent(
                        title = "按 hint 定位",
                        summary = "hint=boot-missing：SystemUI 里没跑到这段代码，"
                            + "基本就是模块没注入 / 没重启系统界面；"
                            + "hint=no-hook：类找到了但没挂上；"
                            + "hint=no-callback：挂上了但动画回调没来；"
                            + "hint=no-frame：回调来了但开关没开或矩形无效；"
                            + "hint=ok：正常在跟随。",
                    )
                    BasicComponent(
                        title = "按 find 定位",
                        summary = "find=[ctrl=? shade=? state=?] 是三个关键类的查找结果，"
                            + "1 表示找到、0 表示没找到、E 表示查的时候抛异常。",
                    )
                    BasicComponent(
                        title = "按 src / 计数定位",
                        summary = "src=prog 系统真的在给逐帧数据；src=state 走 State 兜底；"
                            + "src=self 系统不给帧、模块自己补的近似动画；src=none 都没起。"
                            + "start/prog 是系统回调次数，state 是 State 构造次数，"
                            + "self 是自驱次数，frames 是真正做变换的帧数。",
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
