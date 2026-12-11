// Kotlin · CommentImageStateTest.kt · JUnit 4 / JVM 11 · 评论图片状态回归
package io.github.fplus.core.helper

import org.junit.Assert.*
import org.junit.Test

class CommentImageStateTest {
    private fun images(vararg names: String) = names.map { CommentMedia(listOf("https://example.org/$it.jpg")) }
    private fun state(): CommentImageState = CommentImageState().apply { bind("a", images("a1", "a2", "a3")) }

    @Test fun parses_current_displayed_page() { assertEquals(1, CommentImageState.parse_page(" 2 / 3 ", 3)) }
    @Test fun accepts_full_width_separator() { assertEquals(1, CommentImageState.parse_page("2／3", 3)) }
    @Test fun rejects_unrelated_numeric_prefixes() {
        for (text in listOf("第2张", "2", "2/3张", "2/3 extra", "", "1/0")) assertNull(CommentImageState.parse_page(text, 3))
    }
    @Test fun rejects_out_of_range_or_wrong_total() {
        for (text in listOf("0/3", "4/3", "2/9", "999999999999999999/3")) assertNull(CommentImageState.parse_page(text, 3))
    }
    @Test fun resets_page_when_switching_comments() {
        val state = state(); state.update_page("3/3"); state.bind("b", images("b1", "b2"))
        assertEquals(images("b1").single(), state.current_media())
    }
    @Test fun different_comments_with_identical_images_reset_page() {
        val state = state(); state.update_page("3/3"); state.bind("different-comment", images("a1", "a2", "a3"))
        assertEquals(images("a1").single(), state.current_media())
    }
    @Test fun retains_page_for_repeated_same_comment_update() {
        val state = state(); state.update_page("2/3"); state.bind("a", images("a1", "a2", "a3"))
        assertEquals(images("a2").single(), state.current_media())
    }
    @Test fun resets_page_when_image_order_changes() {
        val state = state(); state.update_page("3/3"); state.bind("a", images("a3", "a2", "a1"))
        assertEquals(images("a3").single(), state.current_media())
    }
    @Test fun invalid_page_discards_previous_index() {
        val state = state(); state.update_page("3/3"); state.update_page("第1张")
        assertEquals(images("a1").single(), state.current_media())
    }
    @Test fun out_of_range_returns_first_instead_of_last() {
        val state = state(); state.update_page("999/3")
        assertEquals(images("a1").single(), state.current_media())
    }
    @Test fun empty_comment_clears_previous_image() {
        val state = state(); state.update_page("3/3"); state.bind("b", emptyList())
        assertEquals(0, state.image_count); assertNull(state.current_media())
    }
    @Test fun owners_do_not_share_comment_or_page_state() {
        val store = CommentImageStateStore(); val a = Any(); val b = Any()
        store.for_owner(a).bind("a", images("a1", "a2")); store.for_owner(a).update_page("2/2")
        store.for_owner(b).bind("b", images("b1", "b2"))
        assertEquals(images("a2").single(), store.for_owner(a).current_media())
        assertEquals(images("b1").single(), store.for_owner(b).current_media())
    }
    @Test fun snapshots_are_not_mutated_by_input_lists() {
        val urls = mutableListOf("https://example.org/original.jpg")
        val input = mutableListOf(CommentMedia(urls)); val state = CommentImageState()
        state.bind("a", input); urls.clear(); input.clear()
        assertEquals("https://example.org/original.jpg", state.current_media()?.image_urls?.single())
    }
    @Test fun page_event_before_media_does_not_leak_into_new_comment() {
        val state = CommentImageState(); state.update_page("3/3"); state.bind("a", images("a1", "a2", "a3"))
        assertEquals(images("a1").single(), state.current_media())
    }
    @Test fun saving_reads_the_observer_state_for_the_constructor_fragment() {
        val store = CommentImageStateStore()
        val fragment = Any()
        val observed_state = store.for_owner(fragment)
        observed_state.bind("a", images("a1", "a2"))
        observed_state.update_page("2/2")

        val save_state = requireNotNull(store.existing_for_owner(fragment))
        assertSame(observed_state, save_state)
        assertEquals(images("a2").single(), save_state.current_media())
        observed_state.bind("b", images("b1"))
        assertEquals(images("b1").single(), save_state.current_media())
    }

    @Test fun mixed_pages_bind_only_their_own_motion() {
        val state = CommentImageState()
        val first = CommentMedia(images("a").single().image_urls, motion = CommentMotion("vid-a", listOf("one"), emptyList()))
        val third = CommentMedia(images("c").single().image_urls, motion = CommentMotion("vid-c", listOf("three"), emptyList()))
        state.bind("mixed", listOf(first, images("b").single(), third))
        assertEquals("vid-a", state.select_for_save(listOf("1/3"))?.motion?.video_id)
        assertNull(requireNotNull(state.select_for_save(listOf("2/3"))).motion)
        assertEquals(listOf("three"), requireNotNull(state.select_for_save(listOf("3/3"))).motion?.video_urls)
        assertNull(state.select_for_save(listOf("1/2")))
        assertNull(state.select_for_save(listOf("1/3", "2/3")))
        assertNull(state.select_for_save(emptyList()))
        state.bind("reopened", listOf(images("next").single()))
        assertFalse(state.has_motion)
        assertNull(requireNotNull(state.select_for_save(emptyList())).motion)
    }

    @Test fun motion_urls_are_snapshotted_and_missing_video_is_still_motion() {
        val track = mutableListOf("track")
        val original = mutableListOf("still")
        val state = CommentImageState()
        val item = CommentMedia(original, motion = CommentMotion("id", track, original))
        state.bind("live", listOf(item))
        track.clear(); original.clear()
        assertEquals(listOf("track"), state.select_for_save(emptyList())?.motion?.video_urls)
        assertEquals(listOf("still"), state.select_for_save(emptyList())?.motion?.origin_urls)
        state.bind("unavailable", listOf(item))
        assertTrue(state.has_motion)
        assertTrue(requireNotNull(state.select_for_save(emptyList())?.motion).video_urls.isEmpty())
    }

    @Test fun saving_without_observed_state_neither_creates_nor_borrows_state() {
        val store = CommentImageStateStore()
        val fragment = Any()
        val other_fragment = Any()

        assertNull(store.existing_for_owner(fragment))
        store.for_owner(other_fragment).bind("a", images("a1"))
        assertNull(store.existing_for_owner(fragment))
        assertEquals(images("a1").single(), store.existing_for_owner(other_fragment)?.current_media())
    }
}
