// Kotlin · HeifPlaneReaderTest.kt · JUnit4/JVM11 · 行缓存与原始像素地址逐项等价
package io.github.fplus.core.hook.logic

import java.io.IOException
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class HeifPlaneReaderTest {
    @Test fun direct_and_heap_planes_match_absolute_reads_with_crop_padding_and_interleaved_uv() {
        for (direct in listOf(false, true)) for (stride in listOf(1, 2, 3)) {
            val width = 13
            val height = 9
            val row = width * stride + 7
            val start = 5
            val bytes = start + (height - 1) * row + (width - 1) * stride + 1
            val buffer = if (direct) ByteBuffer.allocateDirect(bytes + 10) else ByteBuffer.allocate(bytes + 10)
            repeat(bytes) { buffer.put(it, (it * 19 + 83).toByte()) }
            buffer.position(start)
            buffer.limit(bytes)
            val reader = HeifPlaneReader(buffer, row, stride)
            for (y in (0 until height).toList() + (0 until height).reversed()) {
                for (x in 0 until width) assertEquals(buffer.get(start + y * row + x * stride).toInt() and 255, reader.get(x, y))
            }
            assertEquals(start, buffer.position())
            assertEquals(bytes, buffer.limit())
        }
    }

    @Test fun refuses_truncated_rows_and_invalid_or_overflowing_coordinates() {
        val reader = HeifPlaneReader(ByteBuffer.wrap(ByteArray(11)), 8, 2)
        assertEquals(0, reader.get(1, 1))
        for ((x, y) in listOf(2 to 1, 0 to 2, -1 to 0, 0 to -1, Int.MAX_VALUE to 0, 0 to Int.MAX_VALUE)) {
            assertThrows(IOException::class.java) { reader.get(x, y) }
        }
    }
}
