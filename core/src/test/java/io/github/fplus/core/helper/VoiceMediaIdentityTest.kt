// Kotlin · VoiceMediaIdentityTest.kt · JUnit 4 / JVM 11 · 语音结构体与 VOD 身份隔离回归
package io.github.fplus.core.helper

import org.junit.Assert.*
import org.junit.Test

class VoiceMediaIdentityTest {
    private class GetterAudio(private val identity: String) {
        fun getVid(): String = identity
    }
    private open class ParentAudio(@JvmField val vid: String)
    private class ChildAudio(vid: String) : ParentAudio(vid)
    private class ConflictAudio(@JvmField val vid: String) {
        fun getVid(): String = "voice-b"
    }
    private class UnknownAudio(@JvmField val a: String = "v0d0000000000000000000")
    private class JsonAudio(@JvmField val vid: String, @JvmField val vod: String)

    @Test fun reads_semantic_getter_and_inherited_named_field() {
        assertEquals("voice-a", VoiceMediaIdentity.read_struct_vid(GetterAudio("voice-a")))
        assertEquals("voice-a", VoiceMediaIdentity.read_struct_vid(ChildAudio("voice-a")))
    }

    @Test fun refuses_conflicting_or_unlabelled_identity() {
        assertNull(VoiceMediaIdentity.read_struct_vid(ConflictAudio("voice-a")))
        assertNull(VoiceMediaIdentity.read_struct_vid(UnknownAudio()))
        assertNull(VoiceMediaIdentity.valid_vid(" voice-a "))
    }

    @Test fun vod_must_name_the_same_video_as_the_bound_struct() {
        val source = VoiceMediaSource.from_vod("voice-a", "voice-a", "https://example.org/a.m4a", null)
        assertEquals("voice-a", source?.vid)
        assertEquals("https://example.org/a.m4a", source?.url)
        assertNull(VoiceMediaSource.from_vod("voice-a", "voice-b", "https://example.org/b.m4a", null))
        assertNull(VoiceMediaSource.from_vod("voice-a", null, "https://example.org/b.m4a", null))
        assertNull(VoiceMediaSource.from_vod(null, "voice-a", "https://example.org/a.m4a", null))
    }

    @Test fun backup_only_uses_valid_http_and_never_changes_identity() {
        val source = VoiceMediaSource.from_vod("voice-a", "voice-a", "file:///cache/a", "https://example.org/a.m4a")
        assertEquals("https://example.org/a.m4a", source?.url)
        assertNull(VoiceMediaSource.from_vod("voice-a", "voice-b", null, "https://example.org/b.m4a"))
        assertNull(VoiceMediaSource.from_vod("voice-a", "voice-a", "https://example.org@evil.invalid/a", null))
        assertNull(VoiceMediaIdentity.http_url("https-not-a-url"))
    }

    @Test fun json_candidates_come_only_from_the_bound_struct_fields() {
        val json = "{\"video_id\":\"voice-a\",\"video_list\":[{\"main_url\":\"https://example.org/a.m4a\"}]}"
        assertEquals(listOf(json), VoiceMediaIdentity.vod_json_candidates(JsonAudio("voice-a", json)))
        assertTrue(VoiceMediaIdentity.vod_json_candidates(listOf(JsonAudio("voice-a", json))).isEmpty())
    }
}
