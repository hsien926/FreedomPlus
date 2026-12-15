// Kotlin · VoiceAudioUrlCacheTest.kt · JUnit 4 / JVM 11 · 按 vid 精确隔离缓存
package io.github.fplus.core.helper

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class VoiceAudioUrlCacheTest {
    @Before fun before() = AudioUrlCache.clear()
    @After fun after() = AudioUrlCache.clear()

    @Test fun interleaved_videos_never_fall_back_to_the_latest_url() {
        val a = requireNotNull(VoiceMediaSource.from_vod("voice-a", "voice-a", "https://example.org/a.m4a", null))
        val b = requireNotNull(VoiceMediaSource.from_vod("voice-b", "voice-b", "https://example.org/b.m4a", null))
        AudioUrlCache.put(a)
        AudioUrlCache.put(b)
        assertSame(a, AudioUrlCache.get("voice-a"))
        assertSame(b, AudioUrlCache.get("voice-b"))
        assertNull(AudioUrlCache.get("voice-c"))
        assertNull(AudioUrlCache.get(" voice-a "))
    }

    @Test fun mismatched_vod_cannot_pollute_another_video() {
        val rejected = VoiceMediaSource.from_vod("voice-a", "voice-b", "https://example.org/b.m4a", null)
        rejected?.let(AudioUrlCache::put)
        assertNull(AudioUrlCache.get("voice-a"))
        assertNull(AudioUrlCache.get("voice-b"))
    }

    @Test fun lru_is_bounded_and_access_preserves_the_exact_video() {
        for (index in 0..63) AudioUrlCache.put(source(index))
        assertNotNull(AudioUrlCache.get("voice-0"))
        AudioUrlCache.put(source(64))
        assertNotNull(AudioUrlCache.get("voice-0"))
        assertNull(AudioUrlCache.get("voice-1"))
        assertEquals("https://example.org/64.m4a", AudioUrlCache.get("voice-64")?.url)
    }

    private fun source(index: Int) = requireNotNull(
        VoiceMediaSource.from_vod("voice-$index", "voice-$index", "https://example.org/$index.m4a", null),
    )
}
