// Kotlin · HeifPlaneReader.kt · JVM / Android API24+ · 保持像素不变的 YUV 行缓存
package io.github.fplus.core.hook.logic

import java.io.IOException
import java.nio.ByteBuffer

/** MediaCodec 的直接缓冲区逐像素读取开销很高；每行只批量读取一次，兼容交错 UV 和末行无填充。 */
internal class HeifPlaneReader(buffer: ByteBuffer, private val row_stride: Int, private val pixel_stride: Int) {
    private val source = buffer.duplicate()
    private val start = source.position()
    private var cached_y = -1
    private var cached_length = 0
    private val row: ByteArray

    init {
        if (row_stride !in 1..4_194_304 || pixel_stride < 1 || pixel_stride > row_stride) {
            throw IOException("HEIF 像素行步幅无效")
        }
        row = ByteArray(minOf(row_stride, source.remaining()))
    }

    fun get(x: Int, y: Int): Int {
        if (x < 0 || y < 0) throw IOException("HEIF 像素坐标无效")
        if (cached_y != y) {
            val offset = start.toLong() + y.toLong() * row_stride
            if (offset >= source.limit()) throw IOException("HEIF 像素行被截断")
            cached_length = minOf(row.size, source.limit() - offset.toInt())
            source.position(offset.toInt())
            source.get(row, 0, cached_length)
            cached_y = y
        }
        val index = x.toLong() * pixel_stride
        if (index >= cached_length) throw IOException("HEIF 像素列被截断")
        return row[index.toInt()].toInt() and 255
    }
}
