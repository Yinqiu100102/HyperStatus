package btm.m.hyperstatus

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import top.yukonga.miuix.kmp.theme.ColorSchemeMode

/**
 * 应用内所有界面相关的持久化状态。
 * 集中在这里，是因为主题页现在是独立 Activity，和主界面不在同一个组合树里。
 */
class UiPrefs(ctx: Context) {

    private val sp: SharedPreferences =
        ctx.getSharedPreferences("hidepill_ui", Context.MODE_PRIVATE)

    var themeMode: Int
        get() = sp.getInt(K_THEME, 0)
        set(v) = sp.edit().putInt(K_THEME, v).apply()

    var floatingNav: Boolean
        get() = sp.getBoolean(K_FLOAT_NAV, false)
        set(v) = sp.edit().putBoolean(K_FLOAT_NAV, v).apply()

    var liquidGlass: Boolean
        get() = sp.getBoolean(K_GLASS, false)
        set(v) = sp.edit().putBoolean(K_GLASS, v).apply()

    var blurEnabled: Boolean
        get() = sp.getBoolean(K_BLUR, true)
        set(v) = sp.edit().putBoolean(K_BLUR, v).apply()

    companion object {
        private const val K_THEME = "theme_mode"
        private const val K_FLOAT_NAV = "floating_nav"
        private const val K_GLASS = "liquid_glass"
        private const val K_BLUR = "blur_enabled"

        /** 主题三档（Monet 已移除） */
        val MODES = listOf(
            ColorSchemeMode.System,
            ColorSchemeMode.Light,
            ColorSchemeMode.Dark,
        )

        val MODE_LABELS = listOf(
            "跟随系统",
            "浅色",
            "深色",
        )

        fun modeOf(index: Int): ColorSchemeMode =
            MODES.getOrElse(index) { ColorSchemeMode.System }

        fun indexOf(mode: ColorSchemeMode): Int =
            MODES.indexOf(mode).coerceAtLeast(0)
    }
}

/** 列表项：应用名 + 包名 + 图标 + 是否系统应用 */
data class AppEntry(
    val label: String,
    val pkg: String,
    val icon: ImageBitmap?,
    val isSystem: Boolean,
)

/** 跨 Activity 共享的包名工具 */
object PkgRules {
    fun split(raw: String?): List<String> =
        (raw ?: "")
            .split(Regex("[,\\s]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()

    @Composable
    fun rememberSelected(raw: String?): Set<String> {
        return remember(raw) { split(raw).toSet() }
    }
}

/**
 * 打开 LSPosed 管理器。
 *
 * 只认「包名或应用名里带 lsposed」的包，不按 manager 这类泛词匹配，
 * 也不再退回 android_secret_code://5776733：那个 Intent 在部分 ROM（HyperOS
 * 就是其中之一）上会被 com.android.shell 的 receiver 接走，于是「打开 LSPosed」
 * 变成了打开 shell。找不到就明确报错让用户手动打开，绝不乱跳。
 */
fun openLsposedManager(ctx: Context, onFail: ((String) -> Unit)? = null) {
    val pm = ctx.packageManager

    fun launch(intent: Intent): Boolean = try {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
        true
    } catch (_: Throwable) {
        false
    }

    /** 包名或应用显示名里带 lsposed 才算 LSPosed 管理器 */
    fun looksLikeLsposed(pkg: String): Boolean {
        if (pkg.contains("lsposed", ignoreCase = true)) return true
        return runCatching {
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        }.getOrNull()?.contains("lsposed", ignoreCase = true) == true
    }

    val known = listOf(
        "org.lsposed.manager",
        "io.github.lsposed.manager",
        "com.lsposed.manager",
    )
    // 内置版/改包名的版本：按应用名兜底扫一遍（QUERY_ALL_PACKAGES 已声明）
    val installed = runCatching {
        pm.getInstalledApplications(0)
            .map { it.packageName }
            .filter { looksLikeLsposed(it) }
    }.getOrDefault(emptyList())

    // 内置版可能改了包名但保留 LSPosed 的 Activity 类名
    val knownClasses = listOf(
        "org.lsposed.manager.ui.activity.SplashActivity",
        "org.lsposed.manager.ui.activity.MainActivity",
    )

    for (pkg in (known + installed).distinct()) {
        pm.getLaunchIntentForPackage(pkg)?.let { if (launch(it)) return }
        for (cls in knownClasses) {
            if (launch(Intent().setClassName(pkg, cls))) return
        }
    }

    onFail?.invoke("没找到 LSPosed 管理器：图标可能被隐藏了，请从模块通知或系统设置里打开")
}
