package btm.m.hyperstatus

import android.content.Intent
import android.content.pm.PackageManager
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
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SliderPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/**
 * 小横条功能：把原来的「行为」和「名单」合并成这一页。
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
                PillFeatureScreen()
            }
        }
    }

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

    @Composable
    private fun PillFeatureScreen() {
        var enabled by remember { mutableStateOf(rdInt(Config.KEY_ENABLED, 1) != 0) }
        var fade by remember {
            mutableIntStateOf(
                rdInt(Config.KEY_FADE, Config.DEFAULT_FADE).coerceIn(0, Config.MAX_FADE),
            )
        }
        var err by remember { mutableStateOf<String?>(null) }
        var pkgsText by remember {
            mutableStateOf(rdStr(Config.KEY_PKGS)?.takeIf { it.isNotBlank() } ?: Config.DEFAULT_PKGS)
        }
        // 模块没被注入时，这一页的开关同样不会生效，得说清楚
        var hookActive by remember { mutableStateOf<Boolean?>(null) }

        val selected = PkgRules.rememberSelected(pkgsText)

        LaunchedEffect(resumeTick.intValue) {
            pkgsText = rdStr(Config.KEY_PKGS)?.takeIf { it.isNotBlank() } ?: Config.DEFAULT_PKGS
            hookActive = withContext(Dispatchers.IO) {
                HookStatus.probe(this@PillFeatureActivity, 1200L) == HookStatus.ACTIVE
            }
        }

        PageScaffold(
            title = "小横条功能",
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
                        top.yukonga.miuix.kmp.basic.BasicComponent(
                            title = "模块未激活",
                            summary = "在 LSPosed 里启用模块并重启系统界面后，这里的设置才会生效",
                        )
                    }
                }
            }

            item { SmallTitle(text = "行为") }
            item {
                val active = hookActive == true
                // 功能总开关关掉后，渐变时长也没有意义，一并置灰
                val detailEnabled = active && enabled
                Card(modifier = Modifier.padding(horizontal = 12.dp)) {
                    SwitchPreference(
                        checked = enabled,
                        onCheckedChange = { v ->
                            enabled = v
                            err = wrInt(Config.KEY_ENABLED, if (v) 1 else 0)
                        },
                        title = "桌面隐藏小横条",
                        enabled = active,
                        summary = when {
                            !active -> "模块未激活，开关不可用"
                            enabled -> "桌面横条已隐藏"
                            else -> "横条始终显示"
                        },
                    )
                    SliderPreference(
                        value = fade.toFloat(),
                        onValueChange = { fade = it.toInt().coerceIn(0, Config.MAX_FADE) },
                        onValueChangeFinished = { err = wrInt(Config.KEY_FADE, fade) },
                        title = "透明度渐变时长",
                        enabled = detailEnabled,
                        summary = when {
                            !active -> "模块未激活，设置不可用"
                            !enabled -> "桌面隐藏小横条关闭时不生效"
                            fade == 0 -> "关闭（立即切换）"
                            else -> "淡入淡出 ${fade}ms"
                        },
                        valueText = "$fade ms",
                        valueRange = 0f..Config.MAX_FADE.toFloat(),
                    )
                    if (err != null) {
                        top.yukonga.miuix.kmp.basic.BasicComponent(
                            title = "提示",
                            summary = err!!,
                        )
                    }
                }
            }

        }
    }
}
