// Kotlin · CommentBrowserSnapshotTest.kt · JUnit 4 / JVM 11 · 旧浏览器媒体容器回归
package io.github.fplus.core.helper

import org.junit.Assert.*
import org.junit.Test

class CommentBrowserSnapshotTest {
    private class Media(val id: String)
    private open class ParentHolder(var current: Media?)
    private class Holder(media: Media?) : ParentHolder(media)
    private class Ambiguous(var first: Media?, var second: Media?)
    private class Unrelated(val media: List<Media>)

    @Test fun selects_unique_typed_field_without_obfuscated_names() {
        val media = Media("a")
        val holder = Holder(media)
        val binding = CommentBrowserSnapshot.resolve(listOf(holder, Unrelated(listOf(media))), Media::class.java)
        assertSame(holder, binding?.holder)
        assertSame(media, binding?.current())
    }

    @Test fun reads_live_value_after_outer_page_changes() {
        val holder = Holder(Media("first"))
        val binding = requireNotNull(CommentBrowserSnapshot.resolve(listOf(holder), Media::class.java))
        val next = Media("next")
        holder.current = next
        assertSame(next, binding.current())
        holder.current = null
        assertNull(binding.current())
    }

    @Test fun null_at_construction_does_not_prevent_later_binding() {
        val holder = Holder(null)
        val binding = requireNotNull(CommentBrowserSnapshot.resolve(listOf(holder), Media::class.java))
        assertNull(binding.current())
        holder.current = Media("loaded")
        assertSame(holder.current, binding.current())
    }

    @Test fun rejects_multiple_media_fields_or_holders() {
        assertNull(CommentBrowserSnapshot.resolve(listOf(Ambiguous(null, null)), Media::class.java))
        assertNull(CommentBrowserSnapshot.resolve(listOf(Holder(null), Holder(null)), Media::class.java))
    }

    @Test fun repeated_reference_is_not_ambiguous_and_owners_remain_separate() {
        val first = Holder(Media("a"))
        val second = Holder(Media("b"))
        val a = requireNotNull(CommentBrowserSnapshot.resolve(listOf(first, first), Media::class.java))
        val b = requireNotNull(CommentBrowserSnapshot.resolve(listOf(second), Media::class.java))
        assertNotSame(a.current(), b.current())
        assertNull(CommentBrowserSnapshot.resolve(listOf(Unrelated(emptyList())), Media::class.java))
    }
}
