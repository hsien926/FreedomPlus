// Kotlin · EmojiGifCheckTest.kt · JUnit 4/JVM 11 · GIF 编码结构及验证回归
package io.github.fplus.core.hook.logic

import io.github.fplus.core.hook.logic.gif.EmojiGifEncoder
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EmojiGifCheckTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun encodes_complete_nonuniform_frames_with_transparency_and_looping() {
        val file = animation(0, true)
        assertArrayEquals("GIF89a".toByteArray(), file.readBytes().copyOf(6))
        val gif = EmojiGifCheck.inspect(file)
        assertEquals(23, gif.width); assertEquals(19, gif.height)
        assertEquals(listOf(7, 12, 19), gif.frames.map { it.delay_cs })
        assertTrue(gif.frames.all { it.full_canvas && it.transparent && it.disposal == 2 })
        assertEquals(0, gif.repeat)
    }

    @Test fun preserves_finite_loops_and_single_play_and_opaque_frames() {
        for (repeat in intArrayOf(-1, 3)) {
            val info = EmojiGifCheck.inspect(animation(repeat, false))
            assertEquals(repeat, info.repeat)
            assertTrue(info.frames.none { it.transparent })
        }
    }

    @Test fun refuses_truncation_bad_footer_and_non_gif() {
        val good = animation(0, true).readBytes()
        for (bytes in listOf(good.copyOf(good.size - 1), good + byteArrayOf(4), "GIF89a-not-a-gif".toByteArray())) {
            val malformed = temp.newFile().apply { writeBytes(bytes) }
            assertThrows(IOException::class.java) { EmojiGifCheck.inspect(malformed) }
        }
    }

    private fun animation(repeat: Int, alpha: Boolean) = temp.newFile().also { file ->
        file.outputStream().use { stream ->
            val encoder = EmojiGifEncoder(stream, 23, 19, repeat, alpha)
            for ((frame, delay) in listOf(7, 12, 19).withIndex()) {
                val pixels = IntArray(23 * 19) { index ->
                    if (alpha && (index + frame) % 7 == 1) 0 else (index * 4567 + frame * 43) or 0xff000000.toInt()
                }
                encoder.addFrame(pixels, delay)
            }
            encoder.finish()
        }
    }
}
