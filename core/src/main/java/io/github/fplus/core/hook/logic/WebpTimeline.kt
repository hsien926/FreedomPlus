// Kotlin · WebpTimeline.kt · JVM / Android 24+ · WebP 动画结构与逐帧时间
package io.github.fplus.core.hook.logic

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

internal object WebpTimeline {
    data class Frame(val x: Int, val y: Int, val width: Int, val height: Int, val duration_ms: Int,
        val dispose: Boolean, val blend: Boolean, val offset: Long, val length: Int, val alpha: Boolean)
    data class Plan(val width: Int, val height: Int, val frames: List<Frame>, val repeat: Int,
        val background: Int, val transparent: Boolean) {
        val durations_ms: LongArray get() = frames.map { it.duration_ms.toLong() }.toLongArray()
    }

    /** 静态 WebP 返回 null；声明为动画但缺帧、越界或截断时抛错。 */
    fun inspect(source: File): Plan? = RandomAccessFile(source, "r").use { input ->
        fun require_file(ok: Boolean, message: String) { if (!ok) throw IOException(message) }
        fun fourcc(): String = ByteArray(4).also(input::readFully).toString(Charsets.US_ASCII)
        fun u24(): Int = input.readUnsignedByte() or (input.readUnsignedByte() shl 8) or (input.readUnsignedByte() shl 16)
        fun u32(): Long = java.lang.Integer.reverseBytes(input.readInt()).toLong() and 0xffffffffL
        require_file(input.length() in 12..HeifEmojiTimeline.MAX_INPUT_BYTES, "WebP 文件长度无效")
        require_file(fourcc() == "RIFF", "WebP RIFF 缺失")
        require_file(u32() + 8 == input.length() && fourcc() == "WEBP", "WebP 长度或类型无效")
        var width = 0
        var height = 0
        var animated = false
        var extended = false
        var animation_header = false
        var background = 0
        var repeat = 0
        var transparent = false
        var count = 0
        val frames = mutableListOf<Frame>()
        while (input.filePointer < input.length()) {
            require_file(++count <= 4096 && input.length() - input.filePointer >= 8, "WebP 块截断或过多")
            val type = fourcc()
            val size = u32()
            val body = input.filePointer
            val end = body + size
            val padded = end + (size and 1)
            require_file(end <= input.length() && padded <= input.length(), "WebP 块长度越界")
            when (type) {
                "VP8X" -> {
                    require_file(!extended && body == 20L && size == 10L, "WebP 扩展头无效")
                    extended = true
                    val flags = input.readUnsignedByte()
                    require_file(flags and 0xc1 == 0 && u24() == 0, "WebP 扩展标志无效")
                    animated = flags and 2 != 0
                    transparent = flags and 16 != 0
                    width = u24() + 1
                    height = u24() + 1
                    require_file(width.toLong() * height <= 1_048_576, "WebP 画布过大")
                }
                "ANIM" -> {
                    require_file(animated && !animation_header && frames.isEmpty() && size == 6L, "WebP 动画头无效")
                    animation_header = true
                    background = u32().toInt()
                    repeat = input.readUnsignedByte() or (input.readUnsignedByte() shl 8)
                }
                "ANMF" -> {
                    require_file(animated && animation_header && size >= 24 && frames.size < 600, "WebP 动画帧无效")
                    val x = u24() * 2
                    val y = u24() * 2
                    val w = u24() + 1
                    val h = u24() + 1
                    val duration = u24()
                    val flags = input.readUnsignedByte()
                    require_file(flags and 0xfc == 0 && x.toLong() + w <= width && y.toLong() + h <= height,
                        "WebP 帧边界无效")
                    val payload = input.filePointer
                    var image = false
                    var alpha = false
                    while (input.filePointer < end) {
                        require_file(end - input.filePointer >= 8, "WebP 帧子块截断")
                        val sub = fourcc()
                        val length = u32()
                        val next = input.filePointer + length + (length and 1)
                        require_file(next <= end && length > 0, "WebP 帧子块越界")
                        when (sub) {
                            "ALPH" -> { require_file(!image && !alpha, "WebP 透明块顺序无效"); alpha = true }
                            "VP8 ", "VP8L" -> { require_file(!image, "WebP 帧图像重复"); image = true }
                            else -> throw IOException("WebP 帧中存在不支持的子块")
                        }
                        input.seek(next)
                    }
                    require_file(image && input.filePointer == end, "WebP 帧图像缺失")
                    frames += Frame(x, y, w, h, duration, flags and 1 != 0, flags and 2 == 0,
                        payload, (end - payload).toInt(), alpha)
                    require_file(width.toLong() * height * frames.size <= 96_000_000L &&
                        frames.sumOf { it.duration_ms.toLong().coerceAtLeast(10) } <= 120_000L, "WebP 动画超出处理上限")
                }
            }
            input.seek(padded)
        }
        if (!animated) return@use null
        require_file(animation_header && frames.isNotEmpty(), "WebP 动画缺少帧")
        if (frames.size == 1) return@use null
        // WebP 非零循环次数包含首次播放；GIF 的非零值表示首次播放之后的重复次数。
        val gif_repeat = when (repeat) { 0 -> 0; 1 -> -1; else -> repeat - 1 }
        Plan(width, height, frames.toList(), gif_repeat, background, transparent || background ushr 24 < 255)
    }
}
