// Kotlin · EmojiMediaSelectionTest.kt · JUnit 4 / JVM 11 · 表情源偏好与真实格式提示
package io.github.fplus.core.hook.logic

import com.freegang.ktutils.io.FileKind
import io.github.fplus.core.config.EmojiAnimateFormat
import org.junit.Assert.*
import org.junit.Test

class EmojiMediaSelectionTest {
    private val video = "https://cdn.example/first.mp4?signature=hidden"
    private val gif = "https://cdn.example/second.GIF?format=webp"
    private val webp = "https://cdn.example/third.webp"

    @Test fun source_preference_keeps_the_original_first_url() {
        assertEquals(video, EmojiMediaSelection.selectUrl(listOf(video, gif, webp), EmojiAnimateFormat.SOURCE))
    }

    @Test fun gif_preference_selects_a_gif_path_case_insensitively() {
        assertEquals(gif, EmojiMediaSelection.selectUrl(listOf(video, gif, webp), EmojiAnimateFormat.GIF))
    }

    @Test fun mp4_preference_selects_a_video_path_before_gif() {
        assertEquals(video, EmojiMediaSelection.selectUrl(listOf(gif, webp, video), EmojiAnimateFormat.MP4))
    }

    @Test fun missing_preferred_variant_falls_back_to_first_source() {
        assertEquals(webp, EmojiMediaSelection.selectUrl(listOf(webp, gif), EmojiAnimateFormat.MP4))
    }

    @Test fun candidate_order_keeps_all_sources_without_rewriting_cdn_parameters() {
        val signed = "https://cdn.example/media~tplv.webp?format=webp&token=a%2Bb"
        assertEquals(listOf(gif, signed, webp), EmojiMediaSelection.candidateUrls(
            listOf(signed, gif, signed, " ", webp), EmojiAnimateFormat.GIF))
    }

    private class Model(val urlList: MutableList<String>)
    private class Sources(val static_url: Model, val animate_url: Model, val preview: Model)
    private open class ParentSources(val animateUrl: Model)
    private class ChildSources(animate: Model, val staticUrl: Model, val firstPreview: Model, val secondPreview: Model) :
        ParentSources(animate)

    @Test fun named_animated_source_precedes_static_even_when_static_field_is_declared_first() {
        val animated = mutableListOf("https://cdn.example/animated", "https://cdn.example/backup")
        val sources = Sources(Model(mutableListOf(webp)), Model(animated), Model(mutableListOf("https://cdn.example/preview")))
        val snapshot = EmojiSourceSnapshot.urls(sources)
        animated.clear()
        assertEquals(listOf("https://cdn.example/animated", "https://cdn.example/backup", "https://cdn.example/preview", webp), snapshot)
    }

    @Test fun empty_animated_source_does_not_hide_static_fallback() {
        assertEquals(listOf(webp), EmojiSourceSnapshot.urls(Sources(Model(mutableListOf(webp)),
            Model(mutableListOf()), Model(mutableListOf()))))
    }

    @Test fun inherited_animation_and_all_url_models_are_retained_per_options_instance() {
        val first = ChildSources(Model(mutableListOf("https://cdn.example/a-motion")),
            Model(mutableListOf("https://cdn.example/a-still")),
            Model(mutableListOf("https://cdn.example/a-preview1")), Model(mutableListOf("https://cdn.example/a-preview2")))
        val second = ChildSources(Model(mutableListOf("https://cdn.example/b-motion")),
            Model(mutableListOf("https://cdn.example/b-still")),
            Model(mutableListOf("https://cdn.example/b-preview1")), Model(mutableListOf("https://cdn.example/b-preview2")))
        val first_snapshot = EmojiSourceSnapshot.urls(first)
        assertEquals(listOf("https://cdn.example/b-motion", "https://cdn.example/b-preview1",
            "https://cdn.example/b-preview2", "https://cdn.example/b-still"), EmojiSourceSnapshot.urls(second))
        assertEquals(listOf("https://cdn.example/a-motion", "https://cdn.example/a-preview1",
            "https://cdn.example/a-preview2", "https://cdn.example/a-still"), first_snapshot)
        assertEquals(first_snapshot, EmojiSourceSnapshot.urls(first))
    }

    @Test fun blank_sources_are_ignored_and_an_empty_list_is_empty() {
        assertEquals(gif, EmojiMediaSelection.selectUrl(listOf("", " ", gif), EmojiAnimateFormat.SOURCE))
        assertNull(EmojiMediaSelection.selectUrl(emptyList(), EmojiAnimateFormat.GIF))
    }

    @Test fun url_query_and_hostname_are_not_file_extensions() {
        assertNull(EmojiMediaSelection.knownExtension("https://gif.example/object?format=.gif"))
        assertEquals("gif", EmojiMediaSelection.knownExtension("https://cdn.example/x.GIF#fragment.mp4"))
    }

    @Test fun heif_sequence_is_not_reported_as_a_saved_mp4() {
        val hint = EmojiMediaSelection.hint(FileKind.HEIC, "pict", EmojiAnimateFormat.MP4)!!
        assertTrue(hint.contains("HEIF 图像序列"))
        assertTrue(hint.contains(".heic"))
        assertTrue(hint.contains("暂不支持转 MP4"))
        assertFalse(hint.contains("已按 MP4 保存"))
    }

    @Test fun matching_video_is_success_without_claiming_its_codec() {
        assertNull(EmojiMediaSelection.hint(FileKind.MP4, "vide", EmojiAnimateFormat.MP4))
        val hint = EmojiMediaSelection.hint(FileKind.MP4, "vide", EmojiAnimateFormat.GIF)!!
        assertTrue(hint.contains("MP4 视频"))
        assertFalse(hint.contains("HEVC"))
    }

    @Test fun pure_audio_is_not_reported_as_video() {
        val hint = EmojiMediaSelection.hint(FileKind.M4A, "soun", EmojiAnimateFormat.MP4)!!
        assertTrue(hint.contains("音频"))
        assertTrue(hint.contains(".m4a"))
    }

    @Test fun unknown_content_is_reported_as_unconverted_raw_data() {
        val hint = EmojiMediaSelection.hint(null, null, EmojiAnimateFormat.GIF)!!
        assertTrue(hint.contains(".bin"))
        assertTrue(hint.contains("未进行转码"))
    }
}
