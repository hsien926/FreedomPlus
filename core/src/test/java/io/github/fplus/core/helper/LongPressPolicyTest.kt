// Kotlin · LongPressPolicyTest.kt · JUnit 4 / JVM 11 · 视频长按区域策略回归测试
package io.github.fplus.core.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LongPressPolicyTest {
    private val width = 1080
    private val height = 2400

    @Test fun defaults_open_plugin_menu_on_top_and_native_on_bottom() {
        assertTrue(LongPressPolicy.DEFAULT_ENABLED)
        assertEquals(LongPressAction.PLUGIN_MENU, LongPressPolicy.DEFAULT_TOP_ACTION)
        assertEquals(LongPressAction.NATIVE_MENU, LongPressPolicy.DEFAULT_BOTTOM_ACTION)

        val top = LongPressPolicy.resolveAction(
            enabled = true,
            topAction = LongPressPolicy.DEFAULT_TOP_ACTION,
            bottomAction = LongPressPolicy.DEFAULT_BOTTOM_ACTION,
            x = 540f,
            y = 800f,
            width = width,
            height = height,
        )
        val bottom = LongPressPolicy.resolveAction(
            enabled = true,
            topAction = LongPressPolicy.DEFAULT_TOP_ACTION,
            bottomAction = LongPressPolicy.DEFAULT_BOTTOM_ACTION,
            x = 540f,
            y = 1600f,
            width = width,
            height = height,
        )

        assertEquals(LongPressAction.PLUGIN_MENU, top)
        assertTrue(LongPressPolicy.shouldBlockNative(top))
        assertTrue(LongPressPolicy.shouldTriggerPlugin(top))

        assertEquals(LongPressAction.NATIVE_MENU, bottom)
        assertFalse(LongPressPolicy.shouldBlockNative(bottom))
        assertFalse(LongPressPolicy.shouldTriggerPlugin(bottom))
    }

    @Test fun disabled_master_switch_always_keeps_native_menu() {
        val action = LongPressPolicy.resolveAction(
            enabled = false,
            topAction = LongPressAction.DISABLED,
            bottomAction = LongPressAction.PLUGIN_MENU,
            x = 540f,
            y = 200f,
            width = width,
            height = height,
        )
        assertEquals(LongPressAction.NATIVE_MENU, action)
        assertFalse(LongPressPolicy.shouldBlockNative(action))
    }

    @Test fun edge_zones_reserve_native_fast_forward() {
        val left = LongPressPolicy.resolveAction(
            enabled = true,
            topAction = LongPressAction.PLUGIN_MENU,
            bottomAction = LongPressAction.DISABLED,
            x = 100f,
            y = 400f,
            width = width,
            height = height,
        )
        val right = LongPressPolicy.resolveAction(
            enabled = true,
            topAction = LongPressAction.PLUGIN_MENU,
            bottomAction = LongPressAction.DISABLED,
            x = 1000f,
            y = 2000f,
            width = width,
            height = height,
        )
        assertEquals(LongPressAction.NATIVE_MENU, left)
        assertEquals(LongPressAction.NATIVE_MENU, right)
    }

    @Test fun midpoint_is_classified_consistently_as_bottom_half() {
        val justAbove = LongPressPolicy.resolveAction(
            enabled = true,
            topAction = LongPressAction.MODULE_SETTING,
            bottomAction = LongPressAction.DISABLED,
            x = 540f,
            y = 1199.5f,
            width = width,
            height = height,
        )
        val exactMid = LongPressPolicy.resolveAction(
            enabled = true,
            topAction = LongPressAction.MODULE_SETTING,
            bottomAction = LongPressAction.DISABLED,
            x = 540f,
            y = 1200f,
            width = width,
            height = height,
        )
        assertEquals(LongPressAction.MODULE_SETTING, justAbove)
        assertEquals(LongPressAction.DISABLED, exactMid)
        assertTrue(LongPressPolicy.shouldBlockNative(exactMid))
        assertFalse(LongPressPolicy.shouldTriggerPlugin(exactMid))
    }

    @Test fun invalid_dimensions_and_unknown_codes_fall_back_safely() {
        assertEquals(
            LongPressAction.NATIVE_MENU,
            LongPressPolicy.resolveAction(true, LongPressAction.DISABLED, LongPressAction.DISABLED, 100f, 100f, 0, height),
        )
        assertEquals(
            LongPressAction.NATIVE_MENU,
            LongPressPolicy.resolveAction(true, LongPressAction.DISABLED, LongPressAction.DISABLED, 100f, 100f, width, -1),
        )
        assertEquals(
            LongPressAction.PLUGIN_MENU,
            LongPressAction.fromCode(99, LongPressAction.PLUGIN_MENU),
        )
    }

    @Test fun summary_reflects_enabled_and_selected_actions() {
        assertEquals(
            "已关闭（全屏保留抖音原生菜单），点击配置",
            LongPressPolicy.summary(false, LongPressAction.PLUGIN_MENU, LongPressAction.NATIVE_MENU),
        )
        assertEquals(
            "上半：插件菜单面板 / 下半：抖音原生菜单（点击自定义）",
            LongPressPolicy.summary(true, LongPressAction.PLUGIN_MENU, LongPressAction.NATIVE_MENU),
        )
    }

    @Test fun legacy_configuration_migration_preserves_all_eight_combinations() {
        data class Case(
            val setting: Boolean,
            val neat: Boolean,
            val mode: Boolean,
            val expected: LongPressPolicy.MigratedConfig,
        )
        val cases = listOf(
            Case(true, false, false, LongPressPolicy.MigratedConfig(true, LongPressAction.MODULE_SETTING, LongPressAction.NATIVE_MENU)),
            Case(true, false, true, LongPressPolicy.MigratedConfig(true, LongPressAction.MODULE_SETTING, LongPressAction.NATIVE_MENU)),
            Case(true, true, false, LongPressPolicy.MigratedConfig(true, LongPressAction.MODULE_SETTING, LongPressAction.PLUGIN_MENU)),
            Case(true, true, true, LongPressPolicy.MigratedConfig(true, LongPressAction.MODULE_SETTING, LongPressAction.PLUGIN_MENU)),
            Case(false, false, false, LongPressPolicy.MigratedConfig(false, LongPressAction.NATIVE_MENU, LongPressAction.NATIVE_MENU)),
            Case(false, false, true, LongPressPolicy.MigratedConfig(false, LongPressAction.NATIVE_MENU, LongPressAction.NATIVE_MENU)),
            Case(false, true, false, LongPressPolicy.MigratedConfig(true, LongPressAction.NATIVE_MENU, LongPressAction.PLUGIN_MENU)),
            Case(false, true, true, LongPressPolicy.MigratedConfig(true, LongPressAction.PLUGIN_MENU, LongPressAction.NATIVE_MENU)),
        )

        cases.forEach { test ->
            val actual = LongPressPolicy.migrateLegacyConfig(
                LongPressPolicy.LegacyConfig(test.setting, test.neat, test.mode),
                hasAnyNewConfig = false,
            )
            assertEquals(test.expected, actual)
        }
    }

    @Test fun migration_keeps_defaults_for_new_install_without_legacy_keys() {
        assertEquals(null, LongPressPolicy.migrateLegacyConfig(null, hasAnyNewConfig = false))
    }

    @Test fun migration_never_overwrites_partial_new_configuration() {
        val legacy = LongPressPolicy.LegacyConfig(
            isLongPressSetting = true,
            isNeatMode = true,
            longPressMode = false,
        )
        assertEquals(null, LongPressPolicy.migrateLegacyConfig(legacy, hasAnyNewConfig = true))
    }
}
