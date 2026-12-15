// Kotlin · NativeLibraryCache.kt · JVM 11 / Android API 24+ · 原生库升级校验
package io.github.fplus.core.helper

import java.io.File
import java.util.zip.CRC32

internal object NativeLibraryCache {
    fun matches(file: File, expectedSize: Long, expectedCrc: Long): Boolean {
        if (!file.isFile || expectedSize <= 0 || expectedCrc < 0 || file.length() != expectedSize) return false
        return runCatching {
            val crc = CRC32()
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    crc.update(buffer, 0, count)
                }
            }
            crc.value == expectedCrc
        }.getOrDefault(false)
    }
}
