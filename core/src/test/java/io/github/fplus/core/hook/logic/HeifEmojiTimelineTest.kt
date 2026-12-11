// Kotlin · HeifEmojiTimelineTest.kt · JUnit 4/JVM 11 · HEIF 表情帧表及循环回归
package io.github.fplus.core.hook.logic

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HeifEmojiTimelineTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun converts_nonuniform_frame_intervals_without_cumulative_drift() {
        assertArrayEquals(intArrayOf(10, 15, 10, 20), HeifEmojiTimeline.gif_delays(longArrayOf(100_000, 150_000, 100_000, 200_000)))
        val result = HeifEmojiTimeline.gif_delays(LongArray(160) { 66_000 })
        assertEquals(1056, result.sum())
        assertEquals(setOf(6, 7), result.toSet())
        assertArrayEquals(intArrayOf(1, 1, 2), HeifEmojiTimeline.gif_delays(longArrayOf(1_000, 2_000, 37_000)))
    }

    @Test fun reads_media_scale_and_sample_times_and_defaults_to_loop_for_emoji() {
        val plan = requireNotNull(read(movie(track(1, intArrayOf(66, 107, 48)))))
        assertArrayEquals(longArrayOf(0, 66_000, 173_000), plan.primary.pts_us)
        assertArrayEquals(longArrayOf(66_000, 107_000, 48_000), plan.primary.durations_us)
        assertArrayEquals(intArrayOf(7, 10, 5), plan.delays_cs)
        assertEquals(0, plan.repeat)
        assertFalse(plan.repeat_explicit)
        assertNull(plan.alpha)
    }

    @Test fun uses_ctts_to_sort_presentation_not_decode_order() {
        val plan = requireNotNull(read(movie(track(1, intArrayOf(60, 60, 60), offsets = intArrayOf(0, 60, -60)))))
        assertArrayEquals(longArrayOf(0, 60_000, 120_000), plan.primary.pts_us)
        assertArrayEquals(intArrayOf(6, 6, 6), plan.delays_cs)
    }

    @Test fun only_accepts_alpha_track_linked_to_primary_with_matching_sample_times() {
        val timing = intArrayOf(33, 66, 100)
        val valid = requireNotNull(read(movie(track(1, timing, prem = 2), track(2, timing, alpha_for = 1))))
        assertEquals(2L, valid.alpha?.id)
        assertTrue(valid.premultiplied)
        assertThrows(IOException::class.java) { read(movie(track(1, timing), track(2, intArrayOf(33, 68, 98), alpha_for = 1))) }
        assertThrows(IOException::class.java) { read(movie(track(1, timing), track(2, timing, alpha_for = 2))) }
    }

    @Test fun keeps_explicit_repeat_count_and_rejects_partial_final_cycle() {
        val timing = intArrayOf(30, 60)
        val finite = requireNotNull(read(movie(track(1, timing, repeat_for = 270))))
        assertEquals(2, finite.repeat) // 三次播放：一次初播加两次重复
        assertTrue(finite.repeat_explicit)
        val infinite = requireNotNull(read(movie(track(1, timing, repeat_for = -1))))
        assertEquals(0, infinite.repeat)
        assertTrue(infinite.repeat_explicit)
        assertThrows(IOException::class.java) { read(movie(track(1, timing, repeat_for = 205))) }
    }

    @Test fun still_heic_and_a_single_picture_have_no_animation() {
        assertNull(read(box("ftyp", four("heic") + ints(0) + four("mif1")) + box("meta", ints(0))))
        assertNull(read(movie(track(1, intArrayOf(90)))))
        assertThrows(IOException::class.java) { read(box("ftyp", four("msf1") + ints(0) + four("hevc"))) }
    }

    @Test fun rejects_bad_sample_counts_and_truncated_box() {
        assertThrows(IOException::class.java) { read(movie(track(1, intArrayOf(66, 70), size_count = 3))) }
        val bytes = movie(track(1, intArrayOf(42, 79)))
        assertThrows(IOException::class.java) { read(bytes.copyOf(bytes.size - 1)) }
    }

    private fun read(source: ByteArray) = HeifEmojiTimeline.inspect(temp.newFile().apply { writeBytes(source) })

    private fun movie(vararg tracks: ByteArray): ByteArray = box("ftyp", four("msf1") + ints(0) + four("hevc")) +
        box("moov", box("mvhd", ByteBuffer.allocate(100).putInt(12, 1000).array()) + tracks.fold(byteArrayOf(), ByteArray::plus)) +
        box("mdat", byteArrayOf(1, 2, 3))

    // 这些是容器表回归夹具，像素解码另用真实设备样本验证。
    private fun track(id: Int, durations: IntArray, offsets: IntArray? = null, alpha_for: Int? = null,
        prem: Int? = null, repeat_for: Int? = null, size_count: Int = durations.size): ByteArray {
        val cycle = durations.sum()
        val main = ByteBuffer.allocate(84).putInt(12, id).putInt(20, repeat_for ?: cycle).array()
        val media = ByteBuffer.allocate(24).putInt(12, 1000).putInt(16, cycle).array()
        val sample = ByteBuffer.allocate(78).putShort(24, 24.toShort()).putShort(26, 20.toShort()).array()
        val aux = alpha_for?.let { box("auxi", ints(0) + "urn:mpeg:hevc:2015:auxid:1\u0000".toByteArray()) } ?: byteArrayOf()
        val codec = box("hvc1", sample + box("hvcC", ByteArray(23)) + aux)
        val sizes = box("stsz", ints(0, 100, size_count))
        val times = box("stts", ints(0, durations.size) + durations.fold(byteArrayOf()) { a, b -> a + ints(1, b) })
        val composition = offsets?.let { box("ctts", ints(0x01000000, it.size) + it.fold(byteArrayOf()) { a, b -> a + ints(1, b) }) } ?: byteArrayOf()
        val refs = when {
            alpha_for != null -> box("tref", box("auxl", ints(alpha_for)))
            prem != null -> box("tref", box("prem", ints(prem)))
            else -> byteArrayOf()
        }
        val edit = repeat_for?.let { box("edts", box("elst", ints(1, 1, cycle, 0, 0x10000))) } ?: byteArrayOf()
        val handler = if (alpha_for != null) "auxv" else "pict"
        return box("trak", box("tkhd", main) + refs + edit + box("mdia", box("mdhd", media) +
            box("hdlr", ints(0, 0) + four(handler) + ByteArray(12)) + box("minf", box("stbl",
                box("stsd", ints(0, 1) + codec) + sizes + times + composition))))
    }

    private fun box(type: String, data: ByteArray) = ints(8 + data.size) + four(type) + data
    private fun four(type: String) = type.toByteArray(Charsets.US_ASCII)
    private fun ints(vararg values: Int): ByteArray = ByteArrayOutputStream().also { bytes ->
        DataOutputStream(bytes).use { out -> values.forEach(out::writeInt) }
    }.toByteArray()
}
