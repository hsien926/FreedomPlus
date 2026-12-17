// Kotlin · WatermarkFreeImageUrlTest.kt · JUnit 4 / JVM 11 · 图文无水印地址优先级回归
package io.github.fplus.core.hook.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WatermarkFreeImageUrlTest {
    private class FeedImage(
        @JvmField val urlList: List<String>? = null,
        @JvmField val downloadUrlList: List<String>? = null,
        @JvmField val watermarkFreeDownloadUrlList: List<String>? = null,
    )

    @Test
    fun prefers_server_watermark_free_download_list() {
        val image = FeedImage(
            urlList = listOf("https://example.org/display.jpg"),
            downloadUrlList = listOf("https://example.org/download-watermarked.jpg"),
            watermarkFreeDownloadUrlList = listOf("https://example.org/download-clean.jpg"),
        )
        assertEquals(listOf("https://example.org/download-clean.jpg"), watermarkFreeImageUrls(image))
    }

    @Test
    fun falls_back_to_display_list_instead_of_watermarked_download_list() {
        val image = FeedImage(
            urlList = listOf("https://example.org/display.jpg"),
            downloadUrlList = listOf("https://example.org/download-watermarked.jpg"),
            watermarkFreeDownloadUrlList = emptyList(),
        )
        assertEquals(listOf("https://example.org/display.jpg"), watermarkFreeImageUrls(image))
    }

    @Test
    fun falls_back_to_download_list_only_when_no_clean_list_exists() {
        val image = FeedImage(downloadUrlList = listOf("https://example.org/download.jpg"))
        assertEquals(listOf("https://example.org/download.jpg"), watermarkFreeImageUrls(image))
    }

    @Test
    fun skips_blank_and_non_http_entries_before_choosing_a_field() {
        val image = FeedImage(
            urlList = listOf("", "not-a-url"),
            watermarkFreeDownloadUrlList = listOf("https://example.org/clean.jpg"),
        )
        assertEquals(listOf("https://example.org/clean.jpg"), watermarkFreeImageUrls(image))
    }

    @Test
    fun returns_empty_for_unknown_structure() {
        assertTrue(watermarkFreeImageUrls(Any()).isEmpty())
    }
}
