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
        var scale by remember {
            mutableIntStateOf(
                rdInt(Config.KEY_AF_SCALE, Config.DEFAULT_AF_SCALE).coerceIn(0, 100)
            )
        }
        var move by remember {
            mutableIntStateOf(
                rdInt(Config.KEY_AF_MOVE, Config.DEFAULT_AF_MOVE).coerceIn(0, 100)
            )
        }
        var alphaFollow by remember { mutableStateOf(rdInt(Config.KEY_AF_ALPHA, 1) != 0) }
        var pillFollow by remember { mutableStateOf(rdInt(Config.KEY_AF_PILL, 1) != 0) }
        var moduleEnabled by remember { mutableStateOf(rdInt(Config.KEY_ENABLED, 1) != 0) }
        var hookActive by remember { mutableStateOf<Boolean?>(null) }
        var diag by remember { mutableStateOf<String?>(rdStr(Config.KEY_AF_DIAG)) }
        var leashDiag by remember { mutableStateOf<String?>(rdStr(Config.KEY_LEASH_DIAG)) }
        var err by remember { mutableStateOf<String?>(null) }

        LaunchedEffect(resumeTick.intValue) {
            enabled = rdInt(Config.KEY_AF_ENABLED, 0) != 0
            scale = rdInt(Config.KEY_AF_SCALE, Config.DEFAULT_AF_SCALE).coerceIn(0, 100)
            move = rdInt(Config.KEY_AF_MOVE, Config.DEFAULT_AF_MOVE).coerceIn(0, 100)
            alphaFollow = rdInt(Config.KEY_AF_ALPHA, 1) != 0
            pillFollow = rdInt(Config.KEY_AF_PILL, 1) != 0
            moduleEnabled = rdInt(Config.KEY_ENABLED, 1) != 0
            diag = rdStr(Config.KEY_AF_DIAG)
            leashDiag = rdStr(Config.KEY_LEASH_DIAG)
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
                            value = scale.toFloat(),
                            onValueChange = { scale = it.toInt().coerceIn(0, 100) },
                            onValueChangeFinished = { err = wrInt(Config.KEY_AF_SCALE, scale) },
                            title = "缩放跟随",
                            enabled = hookActive != false && moduleEnabled,
                            summary = when {
                                scale == 0 -> "不缩放，只做位移"
                                scale == 100 -> "完全缩放到应用卡片大小"
                                else -> "按卡片的 $scale% 尺寸缩放"
                            },
                            valueText = "$scale%",
                            valueRange = 0f..100f,
                        )
                        SliderPreference(
                            value = move.toFloat(),
                            onValueChange = { move = it.toInt().coerceIn(0, 100) },
                            onValueChangeFinished = { err = wrInt(Config.KEY_AF_MOVE, move) },
                            title = "位移跟随",
                            enabled = hookActive != false && moduleEnabled,
                            summary = when {
                                move == 0 -> "不位移"
                                move == 100 -> "完全跟随卡片中心"
                                else -> "跟随卡片位置的 $move%"
                            },
                            valueText = "$move%",
                            valueRange = 0f..100f,
                        )
                        SwitchPreference(
                            checked = alphaFollow,
                            onCheckedChange = { v ->
                                alphaFollow = v
                                err = wrInt(Config.KEY_AF_ALPHA, if (v) 1 else 0)
                            },
                            title = "跟随淡入淡出",
                            enabled = hookActive != false && moduleEnabled,
                            summary = if (alphaFollow) {
                                "状态栏内容跟着动画进度淡入淡出"
                            } else {
                                "只做缩放位移，不改变不透明度"
                            },
                        )
                        SwitchPreference(
                            checked = pillFollow,
                            onCheckedChange = { v ->
                                pillFollow = v
                                err = wrInt(Config.KEY_AF_PILL, if (v) 1 else 0)
                            },
                            title = "小横条一起跟随",
                            enabled = hookActive != false && moduleEnabled,
                            summary = if (pillFollow) {
                                "底部手势小横条跟状态栏走同一套变换"
                            } else {
                                "只让状态栏跟随，小横条保持原位"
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
                        title = "SystemUI 侧 canvas 方案（已删除）",
                        summary = "0.4.1 已把 canvas 那套自驱删干净：4.0 的状态栏不参与那段动画，"
                            + "改它自己的绘制只会和 system_server 侧打架，就是之前「瞎动」的原因。"
                            + "现在只保留下面这一条 leash 方案。",
                    )
                    BasicComponent(
                        title = "系统服务跟随（模块 ${BuildConfig.VERSION_NAME}）",
                        summary = leashDiag
                            ?: "还没有收到系统服务上报：要在 LSPosed 里把作用域加上「系统服务 / android」，"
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
                        title = "系统服务探测怎么读",
                        summary = "dc=1 抓到 DisplayContent、dp=1 抓到 DisplayPolicy、"
                            + "sb=1 拿到状态栏 WindowState、sbSc=1 说明能拿到它的 SurfaceControl——"
                            + "sbSc=1 就是下一步能做 leash 变换的前提。"
                            + "stub=1 表示这台机器的 WM 里有 MIUI 的 BarFollowAnimationStub。",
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
