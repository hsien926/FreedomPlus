// Kotlin · WebpGifEncoder.kt · Android 24+ · WebP 帧合成与 GIF 编码
package io.github.fplus.core.hook.logic

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import io.github.fplus.core.hook.logic.gif.EmojiGifEncoder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.RandomAccessFile

internal object WebpGifEncoder {
    fun encode(source: File, plan: WebpTimeline.Plan, target: File, checkpoint: () -> Unit): File {
        if (!target.createNewFile()) throw IOException("WebP GIF 输出名称冲突")
        var complete = false
        var allocated: Bitmap? = null
        try {
            val bitmap = Bitmap.createBitmap(plan.width, plan.height, Bitmap.Config.ARGB_8888)
            allocated = bitmap
            val canvas = Canvas(bitmap)
            canvas.drawColor(plan.background, PorterDuff.Mode.SRC)
            val replace = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }
            val blend = Paint()
            val clear = Paint().apply { color = plan.background; xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }
            val pixels = IntArray(plan.width * plan.height)
            val delays = HeifEmojiTimeline.gif_delays(plan.durations_ms.map { it.coerceAtLeast(10) * 1000 }.toLongArray())
            var size = 0L
            object : FilterOutputStream(target.outputStream().buffered()) {
                override fun write(value: Int) { reserve(1); out.write(value) }
                override fun write(bytes: ByteArray, offset: Int, length: Int) { reserve(length); out.write(bytes, offset, length) }
                fun reserve(length: Int) { size += length; if (size > HeifEmojiTimeline.MAX_GIF_BYTES) throw IOException("GIF 输出过大") }
            }.use { output ->
                val writer = EmojiGifEncoder(output, plan.width, plan.height, plan.repeat, plan.transparent)
                RandomAccessFile(source, "r").use { input ->
                    plan.frames.forEachIndexed { index, frame ->
                        checkpoint()
                        val encoded = frame_file(input, frame)
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(encoded, 0, encoded.size, bounds)
                        if (bounds.outWidth != frame.width || bounds.outHeight != frame.height) {
                            throw IOException("WebP 压缩帧尺寸与动画帧头不符")
                        }
                        val decoded = BitmapFactory.decodeByteArray(encoded, 0, encoded.size)
                            ?: throw IOException("系统未能解码 WebP 动画帧")
                        try {
                            if (decoded.width != frame.width || decoded.height != frame.height) throw IOException("WebP 帧尺寸不符")
                            canvas.drawBitmap(decoded, frame.x.toFloat(), frame.y.toFloat(), if (frame.blend) blend else replace)
                            bitmap.getPixels(pixels, 0, plan.width, 0, 0, plan.width, plan.height)
                            checkpoint()
                            writer.addFrame(pixels, delays[index])
                            if (frame.dispose) canvas.drawRect(frame.x.toFloat(), frame.y.toFloat(),
                                (frame.x + frame.width).toFloat(), (frame.y + frame.height).toFloat(), clear)
                        } finally { decoded.recycle() }
                    }
                }
                writer.finish()
            }
            checkpoint()
            complete = true
            return target
        } finally {
            allocated?.recycle()
            if (!complete) target.delete()
        }
    }

    private fun frame_file(input: RandomAccessFile, frame: WebpTimeline.Frame): ByteArray {
        val body = ByteArray(frame.length)
        input.seek(frame.offset)
        input.readFully(body)
        val output = ByteArrayOutputStream(body.size + 30)
        fun ascii(text: String) { output.write(text.toByteArray(Charsets.US_ASCII)) }
        fun little(value: Int, count: Int) { repeat(count) { output.write(value ushr (it * 8) and 255) } }
        ascii("RIFF")
        little(4 + body.size + if (frame.alpha) 18 else 0, 4)
        ascii("WEBP")
        if (frame.alpha) {
            ascii("VP8X"); little(10, 4); little(16, 4)
            little(frame.width - 1, 3); little(frame.height - 1, 3)
        }
        output.write(body)
        return output.toByteArray()
    }
}
