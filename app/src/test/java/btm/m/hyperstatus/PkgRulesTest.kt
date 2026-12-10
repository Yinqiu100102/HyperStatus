package btm.m.hyperstatus

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `hidepill_pkgs` 的解析规则：逗号或空白分隔、去重、排序、忽略空项。
 *
 * 这段逻辑同时被 SystemUI 侧（PillController.loadConfig）和设置界面共用，
 * 出错的表现是「白名单里写了包名却不生效」，所以单独锁一遍。
 */
class PkgRulesTest {

    @Test
    fun split_acceptsCommaAndWhitespace() {
        assertEquals(
            listOf("com.a", "com.b", "com.c"),
            PkgRules.split(" com.b , com.a\tcom.c "),
        )
    }

    @Test
    fun split_deduplicatesAndSorts() {
        assertEquals(listOf("com.x", "com.y"), PkgRules.split("com.y,com.x, com.y"))
    }

    @Test
    fun split_blankInputIsEmpty() {
        assertTrue(PkgRules.split(null).isEmpty())
        assertTrue(PkgRules.split("").isEmpty())
        assertTrue(PkgRules.split("   ").isEmpty())
        assertTrue(PkgRules.split(", ,").isEmpty())
    }

    @Test
    fun default_pkgsParsesToSingleEntry() {
        assertEquals(listOf(Config.DEFAULT_PKGS), PkgRules.split(Config.DEFAULT_PKGS))
    }
}
