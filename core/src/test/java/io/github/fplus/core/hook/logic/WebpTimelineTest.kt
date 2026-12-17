// Kotlin · WebpTimelineTest.kt · JUnit 4 / JVM 11 · WebP 动静态与帧边界回归
package io.github.fplus.core.hook.logic

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class WebpTimelineTest {
    private fun little(value: Int, count: Int): ByteArray = ByteArray(count) { (value ushr (it * 8)).toByte() }
    private fun chunk(type: String, bytes: ByteArray): ByteArray = type.toByteArray(Charsets.US_ASCII) +
        little(bytes.size, 4) + bytes + if (bytes.size % 2 == 1) byteArrayOf(0) else byteArrayOf()
    private fun file(vararg chunks: ByteArray): File {
        val body = "WEBP".toByteArray() + chunks.fold(byteArrayOf()) { all, chunk -> all + chunk }
        return File.createTempFile("webp-timeline-", ".webp").apply {
            writeBytes("RIFF".toByteArray() + little(body.size, 4) + body)
            deleteOnExit()
        }
    }
    private fun extended(flags: Int = 0x12): ByteArray = chunk("VP8X", little(flags, 4) + little(3, 3) + little(3, 3))
    private fun animation(loop: Int = 0): ByteArray = chunk("ANIM", little(0, 4) + little(loop, 2))
    private fun frame(x: Int = 0, y: Int = 0, width: Int = 4, height: Int = 4,
        duration: Int = 40, flags: Int = 0): ByteArray = chunk("ANMF",
        little(x / 2, 3) + little(y / 2, 3) + little(width - 1, 3) + little(height - 1, 3) +
            little(duration, 3) + little(flags, 1) + chunk("VP8 ", byteArrayOf(1, 2, 3)))

    @Test fun ordinary_webp_is_static_without_inventing_frames() {
        assertNull(WebpTimeline.inspect(file(chunk("VP8 ", byteArrayOf(1, 2, 3)))))
    }

    @Test fun actual_animation_keeps_frame_rectangle_blend_disposal_and_timing() {
        val plan = WebpTimeline.inspect(file(extended(), animation(), frame(duration = 25),
            frame(x = 2, y = 2, width = 2, height = 2, duration = 75, flags = 3)))!!
        assertEquals(4, plan.width)
        assertEquals(4, plan.height)
        assertEquals(2, plan.frames.size)
        assertArrayEquals(longArrayOf(25, 75), plan.durations_ms)
        assertTrue(plan.frames[0].blend)
        assertFalse(plan.frames[1].blend)
        assertTrue(plan.frames[1].dispose)
        assertEquals(2, plan.frames[1].x)
        assertEquals(2, plan.frames[1].y)
        assertTrue(plan.transparent)
        assertEquals(0, plan.repeat)
    }

    @Test fun finite_webp_loops_are_mapped_to_gif_repeat_semantics() {
        assertEquals(-1, WebpTimeline.inspect(file(extended(), animation(1), frame(), frame()))!!.repeat)
        assertEquals(2, WebpTimeline.inspect(file(extended(), animation(3), frame(), frame()))!!.repeat)
    }

    @Test fun one_animation_frame_is_still_not_a_moving_image() {
        assertNull(WebpTimeline.inspect(file(extended(), animation(), frame())))
    }

    @Test(expected = IOException::class) fun animation_without_frames_is_rejected() {
        WebpTimeline.inspect(file(extended(), animation()))
    }

    @Test(expected = IOException::class) fun animation_frame_outside_canvas_is_rejected() {
        WebpTimeline.inspect(file(extended(), animation(), frame(), frame(x = 2)))
    }

    @Test(expected = IOException::class) fun truncated_riff_is_rejected() {
        val source = file(extended(), animation(), frame(), frame())
        source.writeBytes(source.readBytes().dropLast(1).toByteArray())
        WebpTimeline.inspect(source)
    }

    @Test(expected = IOException::class) fun animation_without_extended_animation_flag_is_rejected() {
        WebpTimeline.inspect(file(extended(0x10), animation(), frame(), frame()))
    }
}
