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
        get() = sp.getBoolean(K_FLOAT_NAV, true)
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
 * 之前用「包名含 lsp 且含 manager」做模糊匹配，会把无关应用（各种 manager）
 * 也命中，点一下跳到了错的软件。现在只认 lsposed 这一个关键字，
 * 并且要求它出现在包名或 Activity 类名里；全都找不到就报错，不再瞎跳。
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

    // 一级：LSPosed 的标准包名
    for (pkg in listOf(
        "org.lsposed.manager",
        "io.github.lsposed.manager",
        "com.lsposed.manager",
    )) {
        pm.getLaunchIntentForPackage(pkg)?.let { if (launch(it)) return }
    }

    // 二级：遍历桌面入口，只认包名或 Activity 类名里含 lsposed 的
    val launchers = runCatching {
        pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            0,
        )
    }.getOrDefault(emptyList())

    val hit = launchers.firstOrNull { ri ->
        val pkg = ri.activityInfo.packageName.lowercase()
        val cls = ri.activityInfo.name.lowercase()
        pkg.contains("lsposed") || cls.contains("lsposed")
    }
    if (hit != null) {
        val intent = Intent().apply {
            setClassName(hit.activityInfo.packageName, hit.activityInfo.name)
        }
        if (launch(intent)) return
    }

    // 三级：有些内置版改了包名，但保留 LSPosed 的 Activity 类名
    val knownClasses = listOf(
        "org.lsposed.manager.ui.activity.MainActivity",
        "org.lsposed.manager.ui.activity.SplashActivity",
    )
    val packages = launchers.map { it.activityInfo.packageName }.distinct()
    for (pkg in packages) {
        for (cls in knownClasses) {
            val intent = Intent().apply { setClassName(pkg, cls) }
            if (launch(intent)) return
        }
    }

    // 四级：LSPosed 的拨号密令
    val secret = Intent("android.telephony.action.SECRET_CODE").apply {
        data = android.net.Uri.parse("android_secret_code://5776733")
    }
    if (launch(secret)) return

    onFail?.invoke("没找到 LSPosed 管理器，请确认已安装")
}
