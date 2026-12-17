// Kotlin · AdFeedAigcLayoutGuardTest.kt · JUnit 4 / JVM 11 · AIGC 布局判定边界
package io.github.fplus.core.hook.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdFeedAigcLayoutGuardTest {
    @Test
    fun healthy_layout_is_not_skipped() {
        assertFalse(AdFeedAigcLayoutGuard.shouldSkip(AdFeedAigcLayoutGuard.LayoutProbe(true, emptyList())))
    }

    @Test
    fun missing_container_is_skipped() {
        assertTrue(AdFeedAigcLayoutGuard.shouldSkip(AdFeedAigcLayoutGuard.LayoutProbe(false, emptyList())))
        assertTrue(AdFeedAigcLayoutGuard.shouldSkip(AdFeedAigcLayoutGuard.LayoutProbe(false, listOf("oul"))))
    }

    @Test
    fun each_required_view_missing_is_skipped() {
        for (name in AdFeedAigcLayoutGuard.REQUIRED_VIEW_NAMES) {
            assertTrue(
                "missing $name should skip",
                AdFeedAigcLayoutGuard.shouldSkip(AdFeedAigcLayoutGuard.LayoutProbe(true, listOf(name))),
            )
        }
    }

    @Test
    fun multiple_missing_views_are_skipped() {
        assertTrue(
            AdFeedAigcLayoutGuard.shouldSkip(
                AdFeedAigcLayoutGuard.LayoutProbe(true, listOf("oul", "oog", "g0w")),
            ),
        )
    }

    @Test
    fun unresolved_layout_fails_open() {
        assertFalse(AdFeedAigcLayoutGuard.shouldSkip(null))
    }

    @Test
    fun required_views_include_all_40_3_0_aigc_children() {
        assertEquals(
            setOf("oul", "oog", "g0w", "5a2", "7f6", "44c"),
            AdFeedAigcLayoutGuard.REQUIRED_VIEW_NAMES.toSet(),
        )
    }
}