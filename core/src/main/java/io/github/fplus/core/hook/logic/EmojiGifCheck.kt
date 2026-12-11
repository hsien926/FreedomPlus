// Kotlin · EmojiGifCheck.kt · JVM 11 / Android API 24+ · 发布前逐块验证 GIF
package io.github.fplus.core.hook.logic

import java.io.DataInputStream
import java.io.File
import java.io.IOException

internal object EmojiGifCheck {
    data class Frame(val delay_cs: Int, val transparent: Boolean, val disposal: Int, val full_canvas: Boolean)
    data class Gif(val width: Int, val height: Int, val frames: List<Frame>, val repeat: Int)

    fun inspect(file: File, checkpoint: () -> Unit = {}): Gif {
        if (file.length() !in 14L..HeifEmojiTimeline.MAX_GIF_BYTES) throw IOException("无效的 GIF 文件长度")
        return DataInputStream(file.inputStream().buffered()).use { input -> read(input, checkpoint) }
    }

    private fun read(input: DataInputStream, checkpoint: () -> Unit): Gif {
        fun byte() = input.readUnsignedByte()
        fun short() = byte() or (byte() shl 8)
        fun ascii(length: Int) = ByteArray(length).also(input::readFully).toString(Charsets.US_ASCII)
        val scratch = ByteArray(768)
        fun skip(length: Int) = input.readFully(scratch, 0, length)
        fun blocks(): Boolean {
            var seen = false
            var count = 0
            while (true) {
                val length = byte()
                if (length == 0) return seen
                seen = true
                if (++count and 1023 == 0) checkpoint()
                skip(length)
            }
        }
        fun fail(reason: String): Nothing = throw IOException(reason)
        if (ascii(6) !in setOf("GIF87a", "GIF89a")) fail("不是有效 GIF 文件头")
        val width = short(); val height = short()
        if (width == 0 || height == 0) fail("GIF 画布尺寸无效")
        val packed = byte()
        val global = if (packed and 0x80 != 0) 2 shl (packed and 7) else 0
        skip(2)
        skip(global * 3)
        var delay = 0
        var transparency = -1
        var disposal = 0
        var repeat = -1
        val frames = mutableListOf<Frame>()
        while (true) {
            checkpoint()
            when (byte()) {
                0x21 -> when (byte()) {
                    0xf9 -> {
                        if (byte() != 4) fail("GIF 帧控制块无效")
                        val options = byte()
                        disposal = (options shr 2) and 7
                        delay = short()
                        val index = byte()
                        transparency = if (options and 1 == 1) index else -1
                        if (byte() != 0) fail("GIF 帧控制块未结束")
                    }
                    0xff -> {
                        val size = byte()
                        val label = ascii(size)
                        if (label == "NETSCAPE2.0" || label == "ANIMEXTS1.0") {
                            if (byte() != 3 || byte() != 1) fail("GIF 循环块无效")
                            val value = short()
                            if (repeat >= 0 && repeat != value) fail("GIF 循环块互相矛盾")
                            repeat = value
                            if (byte() != 0) fail("GIF 循环块未结束")
                        } else if (size > 0) blocks()
                    }
                    0x01 -> { blocks(); delay = 0; transparency = -1; disposal = 0 }
                    else -> blocks()
                }
                0x2c -> {
                    val x = short(); val y = short(); val w = short(); val h = short(); val flags = byte()
                    if (w == 0 || h == 0 || x + w > width || y + h > height) fail("GIF 帧超出画布")
                    val local = if (flags and 0x80 != 0) 2 shl (flags and 7) else 0
                    val palette_size = if (local > 0) local else global
                    if (palette_size == 0 || transparency >= palette_size) fail("GIF 颜色表或透明色索引无效")
                    skip(local * 3)
                    if (byte() !in 2..8 || !blocks()) fail("GIF 帧像素数据不完整")
                    if (frames.size >= 25_000) fail("GIF 帧数过多")
                    frames.add(Frame(delay, transparency >= 0, disposal, x == 0 && y == 0 && w == width && h == height))
                    delay = 0; transparency = -1; disposal = 0
                }
                0x3b -> {
                    if (frames.isEmpty() || input.read() != -1) fail("GIF 缺少有效帧或包含异常尾部")
                    return Gif(width, height, frames, repeat)
                }
                else -> fail("GIF 块标记不存在或损坏")
            }
        }
    }
}
