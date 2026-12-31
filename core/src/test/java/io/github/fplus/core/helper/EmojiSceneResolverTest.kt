// Kotlin · EmojiSceneResolverTest.kt · JUnit 4 / JVM 11 · 场景字段结构回归
package io.github.fplus.core.helper

import org.junit.Assert.*
import org.junit.Test

class EmojiSceneResolverTest {
    private enum class Scene { COMMENT, CHAT }
    private enum class Other { FIRST, SECOND }
    private class Modern(@JvmField val LJJII: Scene)
    private class Legacy(@JvmField val LJJII: Boolean, @JvmField val LJJIII: Scene)
    private class Renamed(@JvmField val unrelated: Other, @JvmField val renamed: Scene)
    private class Ambiguous(@JvmField val first: Scene, @JvmField val second: Scene)
    private class Unknown(@JvmField val LJJII: Boolean)
    private class NullScene(@JvmField val LJJII: Scene? = null)
    private open class Parent(@JvmField val renamed: Scene = Scene.COMMENT)
    private class Child : Parent()

    @Test fun modern_comment_and_chat_keep_known_fast_path() {
        assertEquals(true, EmojiSceneResolver.resolve(Modern(Scene.COMMENT)).comment)
        assertEquals(false, EmojiSceneResolver.resolve(Modern(Scene.CHAT)).comment)
    }

    @Test fun legacy_boolean_is_skipped_and_scene_field_is_used() {
        assertEquals(true, EmojiSceneResolver.resolve(Legacy(false, Scene.COMMENT)).comment)
        assertEquals(false, EmojiSceneResolver.resolve(Legacy(true, Scene.CHAT)).comment)
    }

    @Test fun unique_structural_scene_survives_field_rename_and_inheritance() {
        assertEquals(true, EmojiSceneResolver.resolve(Renamed(Other.FIRST, Scene.COMMENT)).comment)
        assertEquals(true, EmojiSceneResolver.resolve(Child()).comment)
    }

    @Test fun ambiguity_never_guesses_field_order() {
        val result = EmojiSceneResolver.resolve(Ambiguous(Scene.COMMENT, Scene.CHAT))
        assertNull(result.comment)
        assertTrue(result.diagnostic!!.contains("first"))
        assertTrue(result.diagnostic.contains("second"))
    }

    @Test fun missing_and_null_scene_are_diagnosed() {
        assertTrue(EmojiSceneResolver.resolve(Unknown(true)).diagnostic!!.contains("LJJII:boolean"))
        val result = EmojiSceneResolver.resolve(NullScene())
        assertNull(result.comment)
        assertTrue(result.diagnostic!!.contains("is null"))
    }
}
