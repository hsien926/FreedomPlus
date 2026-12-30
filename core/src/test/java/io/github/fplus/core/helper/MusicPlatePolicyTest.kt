// Kotlin · MusicPlatePolicyTest.kt · JUnit 4 / JVM 11 · 音乐唱片默认与切换回归
package io.github.fplus.core.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicPlatePolicyTest {
    @Test
    fun default_keeps_host_rotation_and_gl_path() {
        val restoreRotation = MusicPlatePolicy.DEFAULT_RESTORE_ROTATION
        assertTrue(restoreRotation)
        assertFalse(MusicPlatePolicy.shouldDisableGl(false, restoreRotation))
        assertFalse(MusicPlatePolicy.shouldFreezeRotation(restoreRotation))
    }

    @Test
    fun translucency_uses_native_cover_without_stopping_rotation() {
        assertTrue(MusicPlatePolicy.shouldDisableGl(true, true))
        assertFalse(MusicPlatePolicy.shouldFreezeRotation(true))
    }

    @Test
    fun explicit_pause_disables_gl_for_both_translucency_modes() {
        for (isTranslucent in listOf(false, true)) {
            assertTrue(MusicPlatePolicy.shouldDisableGl(isTranslucent, false))
            assertTrue(MusicPlatePolicy.shouldFreezeRotation(false))
        }
    }

    @Test
    fun resume_returns_to_the_path_selected_by_translucency() {
        for (isTranslucent in listOf(false, true)) {
            val restoredStates = listOf(true, false, true).map { restoreRotation ->
                MusicPlatePolicy.shouldDisableGl(isTranslucent, restoreRotation) to
                    MusicPlatePolicy.shouldFreezeRotation(restoreRotation)
            }
            assertEquals(isTranslucent to false, restoredStates.first())
            assertEquals(true to true, restoredStates[1])
            assertEquals(restoredStates.first(), restoredStates.last())
        }
    }
}
