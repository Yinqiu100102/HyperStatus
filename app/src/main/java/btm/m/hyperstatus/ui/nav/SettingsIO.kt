package btm.m.hyperstatus.ui.nav

import android.content.Context
import android.provider.Settings

/**
 * 页面共用的 Settings.Global 读写。
 *
 * 之前每个 Activity 各自复制一份 rdInt/wrInt/...，改成集中一份，页面只依赖它。
 * 返回值约定：写成功返回 null，失败返回可直接展示给用户的错误文案。
 */
object SettingsIO {

    fun rdStr(ctx: Context, key: String): String? = try {
        Settings.Global.getString(ctx.contentResolver, key)
    } catch (t: Throwable) {
        null
    }

    fun rdInt(ctx: Context, key: String, def: Int): Int = try {
        Settings.Global.getInt(ctx.contentResolver, key, def)
    } catch (t: Throwable) {
        def
    }

    fun wrStr(ctx: Context, key: String, value: String): String? = try {
        Settings.Global.putString(ctx.contentResolver, key, value)
        if (Settings.Global.getString(ctx.contentResolver, key) != value) "写入被拒绝" else null
    } catch (t: Throwable) {
        "写入失败：${t.javaClass.simpleName}"
    }

    fun wrInt(ctx: Context, key: String, value: Int): String? = try {
        Settings.Global.putInt(ctx.contentResolver, key, value)
        if (Settings.Global.getInt(ctx.contentResolver, key, Int.MIN_VALUE) != value) {
            "写入被拒绝"
        } else null
    } catch (t: Throwable) {
        "写入失败：${t.javaClass.simpleName}"
    }

    fun wrLong(ctx: Context, key: String, value: Long): String? = try {
        Settings.Global.putLong(ctx.contentResolver, key, value)
        null
    } catch (t: Throwable) {
        "写入失败：${t.javaClass.simpleName}"
    }

    fun parseHidden(raw: String?): Set<String> =
        (raw ?: "").split(Regex("[,\\s]+")).map { it.trim() }.filter { it.isNotEmpty() }.toSet()
}
