// Kotlin · HeifEmojiDecoder.kt · Android API 24+ · Android 系统完整解码 HEVC 评论表情
package io.github.fplus.core.hook.logic

import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.math.abs

internal object HeifEmojiDecoder {
    private const val MIME = "video/hevc"
    private const val CODEC_TIMEOUT_NS = 12_000_000_000L

    fun stream(
        source: File,
        plan: HeifEmojiTimeline.Plan,
        cache: File,
        checkpoint: () -> Unit,
        consume: (pixels: IntArray, index: Int) -> Unit,
    ) {
        val count = plan.primary.width * plan.primary.height
        val mask = plan.alpha?.let { track ->
            File(cache, "alpha-frames.raw").also { file ->
                if (!file.createNewFile()) throw IOException("透明帧缓存名称冲突")
                val bytes = ByteArray(count)
                file.outputStream().buffered().use { out ->
                    decode(source, track, checkpoint) { image, format, _ ->
                        extract_alpha(image, format, bytes, checkpoint)
                        out.write(bytes)
                    }
                }
                if (file.length() != count.toLong() * track.pts_us.size) throw IOException("透明帧缓存不完整")
            }
        }
        val argb = IntArray(count)
        val alpha = mask?.let { ByteArray(count) }
        val alpha_reader = mask?.inputStream()?.buffered()?.let(::DataInputStream)
        try {
            decode(source, plan.primary, checkpoint) { image, format, index ->
                if (alpha != null) checkNotNull(alpha_reader).readFully(alpha)
                extract_colors(image, format, argb, alpha, plan.premultiplied, checkpoint)
                consume(argb, index)
            }
            if (alpha_reader != null && alpha_reader.read() != -1) throw IOException("透明序列有多余帧")
        } finally {
            alpha_reader?.close()
        }
    }

    private fun decode(
        source: File,
        track: HeifEmojiTimeline.Track,
        checkpoint: () -> Unit,
        consume: (Image, MediaFormat, Int) -> Unit,
    ) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            source.inputStream().use { extractor.setDataSource(it.fd, 0, source.length()) }
            val codecs = (0 until extractor.trackCount).map { index -> index to extractor.getTrackFormat(index) }
                .filter { (_, format) -> format.getString(MediaFormat.KEY_MIME) == MIME }
            val (track_index, input_format) = codecs.singleOrNull { (_, format) ->
                (int_field(format, "track-id", -1).toLong() and 0xffffffffL) == track.id
            } ?: codecs.singleOrNull { track.id == 1L && !it.second.containsKey("track-id") }
                ?: throw IOException("当前系统未识别选定的完整 HEIF 轨道")
            if (int_field(input_format, MediaFormat.KEY_WIDTH, -1) != track.width ||
                int_field(input_format, MediaFormat.KEY_HEIGHT, -1) != track.height ||
                int_field(input_format, MediaFormat.KEY_ROTATION, 0) != 0 ||
                int_field(input_format, MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain) !=
                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
            ) throw IOException("此 HEIF 轨道的尺寸、旋转或位深不受支持")
            val expected = track.pts_us.size
            val declared = int_field(input_format, "frame-count", expected)
            if (declared != expected) throw IOException("系统帧数与 HEIF 帧表不一致")
            extractor.selectTrack(track_index)
            input_format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            val active = start_decoder(input_format)
            codec = active
            var format = input_format
            val info = MediaCodec.BufferInfo()
            var in_count = 0
            var out_count = 0
            var input_done = false
            var output_done = false
            var first_pts = 0L
            var last_progress = System.nanoTime()
            while (!output_done) {
                checkpoint()
                if (System.nanoTime() - last_progress > CODEC_TIMEOUT_NS) throw IOException("解码器等待动画帧超时")
                if (!input_done) {
                    val ix = active.dequeueInputBuffer(2_000)
                    if (ix >= 0) {
                        val buffer = active.getInputBuffer(ix) ?: throw IOException("HEIF 解码输入不可用")
                        buffer.clear()
                        val length = extractor.readSampleData(buffer, 0)
                        if (length < 0) {
                            active.queueInputBuffer(ix, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            input_done = true
                        } else {
                            if (++in_count > expected || length == 0 || length > buffer.capacity() ||
                                extractor.sampleTrackIndex != track_index ||
                                extractor.sampleFlags and (MediaExtractor.SAMPLE_FLAG_ENCRYPTED or MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME) != 0
                            ) throw IOException("HEIF 样本缺失或不是完整帧")
                            active.queueInputBuffer(ix, 0, length, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                        last_progress = System.nanoTime()
                    }
                }
                val output_index = active.dequeueOutputBuffer(info, 5_000)
                if (output_index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) format = active.outputFormat
                if (output_index < 0) continue
                try {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        val pts = info.presentationTimeUs
                        if (out_count == 0) first_pts = pts
                        if (out_count >= expected || abs((pts - first_pts) - (track.pts_us[out_count] - track.pts_us[0])) > 2) {
                            throw IOException("系统输出帧的顺序或时间与 HEIF 帧表不一致")
                        }
                        val image = active.getOutputImage(output_index) ?: throw IOException("系统未输出可读取的 HEIF 像素")
                        image.use {
                            if (it.format != ImageFormat.YUV_420_888 || it.cropRect.width() != track.width ||
                                it.cropRect.height() != track.height || it.planes.size < 3
                            ) throw IOException("系统输出的 HEIF 像素排列不受支持")
                            consume(it, format, out_count++)
                        }
                    }
                } finally {
                    active.releaseOutputBuffer(output_index, false)
                }
                output_done = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                last_progress = System.nanoTime()
            }
            if (in_count != expected || out_count != expected) throw IOException("未能完整解码 HEIF 的全部动画帧")
        } finally {
            try { codec?.release() } finally { extractor.release() }
        }
    }

    private fun start_decoder(format: MediaFormat): MediaCodec {
        var last_failure: Exception? = null
        fun attempt(name: String?): MediaCodec? {
            var decoder: MediaCodec? = null
            var started = false
            return try {
                decoder = if (name == null) MediaCodec.createDecoderByType(MIME) else MediaCodec.createByCodecName(name)
                decoder.configure(format, null, null, 0)
                decoder.start()
                started = true
                decoder
            } catch (failure: Exception) {
                last_failure = failure
                null
            } finally {
                if (!started) runCatching { decoder?.release() }
            }
        }
        attempt(null)?.let { return it }
        // 部分硬件限制最小帧尺寸；小表情改用系统软件解码器，不改分辨率。
        val software = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.asSequence()
            .filter { info -> !info.isEncoder && MIME in info.supportedTypes &&
                (if (Build.VERSION.SDK_INT >= 29) info.isSoftwareOnly else info.name.startsWith("OMX.google.")) }
            .map { it.name }.distinct().take(2)
        for (name in software) attempt(name)?.let { return it }
        throw IOException("系统无可用的 HEIF 序列解码器", last_failure)
    }

    private class Plane(plane: Image.Plane) {
        private val buffer: ByteBuffer = plane.buffer
        private val start = buffer.position()
        private val row = plane.rowStride
        private val pixel = plane.pixelStride
        fun get(x: Int, y: Int): Int = buffer.get(start + y * row + x * pixel).toInt() and 255
    }

    private fun extract_alpha(image: Image, format: MediaFormat, bytes: ByteArray, check: () -> Unit) {
        val rect = image.cropRect
        val y = Plane(image.planes[0])
        val limited = int_field(format, MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL) == MediaFormat.COLOR_RANGE_LIMITED
        var at = 0
        for (row in rect.top until rect.bottom) {
            if (row and 31 == 0) check()
            for (col in rect.left until rect.right) {
                val value = y.get(col, row)
                bytes[at++] = (if (limited) ((value - 16) * 255 + 109).div(219).coerceIn(0, 255) else value).toByte()
            }
        }
    }

    private fun extract_colors(
        image: Image, format: MediaFormat, pixels: IntArray, mask: ByteArray?, premultiplied: Boolean,
        check: () -> Unit,
    ) {
        val rect = image.cropRect
        val planes = image.planes
        val y = Plane(planes[0]); val u = Plane(planes[1]); val v = Plane(planes[2])
        val limited = int_field(format, MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED) != MediaFormat.COLOR_RANGE_FULL
        val standard = int_field(format, MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_PAL)
        val c = when (standard) {
            MediaFormat.COLOR_STANDARD_BT709 -> if (limited) intArrayOf(459, 55, 136, 541) else intArrayOf(403, 48, 120, 475)
            MediaFormat.COLOR_STANDARD_BT2020 -> if (limited) intArrayOf(430, 48, 167, 548) else intArrayOf(377, 42, 146, 482)
            else -> if (limited) intArrayOf(409, 100, 208, 516) else intArrayOf(359, 88, 183, 454)
        }
        var at = 0
        for (row in rect.top until rect.bottom) {
            if (row and 31 == 0) check()
            for (col in rect.left until rect.right) {
                val a = mask?.let { it[at].toInt() and 255 } ?: 255
                if (a < 128) {
                    pixels[at++] = 0
                    continue
                }
                val yy = if (limited) (y.get(col, row) - 16) * 298 else y.get(col, row) * 256
                val uu = u.get(col / 2, row / 2) - 128
                val vv = v.get(col / 2, row / 2) - 128
                var r = ((yy + c[0] * vv + 128) shr 8).coerceIn(0, 255)
                var g = ((yy - c[1] * uu - c[2] * vv + 128) shr 8).coerceIn(0, 255)
                var b = ((yy + c[3] * uu + 128) shr 8).coerceIn(0, 255)
                if (premultiplied && a < 255) {
                    r = ((r * 255 + a / 2) / a).coerceAtMost(255)
                    g = ((g * 255 + a / 2) / a).coerceAtMost(255)
                    b = ((b * 255 + a / 2) / a).coerceAtMost(255)
                }
                pixels[at++] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    private fun int_field(format: MediaFormat, key: String, default: Int) =
        if (format.containsKey(key)) format.getInteger(key) else default
}
