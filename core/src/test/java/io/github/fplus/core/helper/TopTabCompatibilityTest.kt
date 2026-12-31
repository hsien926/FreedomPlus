// Kotlin · TopTabCompatibilityTest.kt · JUnit 4 / JVM 11 · 新旧顶部路径回归
package io.github.fplus.core.helper

import org.junit.Assert.*
import org.junit.Test

class TopTabCompatibilityTest {
    @Test fun clickable_multi_label_summary_is_never_partially_hidden() {
        assertFalse(TopTabCompatibility.may_hide_label(true, false))
        assertTrue(TopTabCompatibility.may_hide_label(true, true))
        assertTrue(TopTabCompatibility.may_hide_label(false, false))
    }

    @Test fun legacy_title_is_recognized() {
        val result = TopTabCompatibility.inspect_names(listOf(
            "com.ss.android.ugc.aweme.homepage.ui.titlebar.MainTitleBar"), false)
        assertTrue(result.title)
        assertFalse(result.strip)
    }

    @Test fun legacy_strip_uses_dynamic_fallback_even_if_new_item_exists() {
        for (available in listOf(false, true)) {
            val result = TopTabCompatibility.inspect_names(listOf(
                "com.ss.android.ugc.aweme.homepage.ui.view.MainTabStripScrollView"), available)
            assertTrue(result.strip)
            assertTrue(result.container_fallback)
        }
    }

    @Test fun modern_417_paths_keep_item_hook_and_title_support() {
        assertTrue(TopTabCompatibility.inspect_names(listOf(
            "com.ss.android.ugc.aweme.homepage.tab.top.ui.titlebar.MainTitleBar"), true).title)
        val names = listOf("com.ss.android.ugc.aweme.homepage.tab.top.ui.tabstrip.scroll.MainTabStripScrollView")
        assertFalse(TopTabCompatibility.inspect_names(names, true).container_fallback)
        assertTrue(TopTabCompatibility.inspect_names(names, false).container_fallback)
    }

    @Test fun unrelated_similar_name_does_not_match() {
        val result = TopTabCompatibility.inspect_names(listOf("other.MainTitleBar", "other.MainTabStripScrollView"), false)
        assertFalse(result.title)
        assertFalse(result.strip)
        assertFalse(result.container_fallback)
    }

    @Test fun known_parent_in_subclass_hierarchy_is_recognized() {
        assertTrue(TopTabCompatibility.inspect_names(listOf("X.CustomStrip",
            "com.ss.android.ugc.aweme.homepage.ui.view.MainTabStripScrollView"), false).strip)
        assertFalse(TopTabCompatibility.inspect(String::class.java, false).title)
    }
}
