// Kotlin · NativeLibraryCacheTest.kt · JUnit 4 / JVM 11 · 原生库同长度升级回归
package io.github.fplus.core.helper

import java.io.File
import java.util.zip.CRC32
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NativeLibraryCacheTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value

    @Test fun accepts_exact_apk_entry_content() {
        val bytes = ByteArray(20000) { (it % 251).toByte() }
        val file = temporary.newFile().apply { writeBytes(bytes) }
        assertTrue(NativeLibraryCache.matches(file, bytes.size.toLong(), crc(bytes)))
    }

    @Test fun rejects_same_size_library_from_previous_version() {
        val old = byteArrayOf(1, 2, 3, 4)
        val replacement = byteArrayOf(4, 3, 2, 1)
        val file = temporary.newFile().apply { writeBytes(old) }
        assertFalse(NativeLibraryCache.matches(file, replacement.size.toLong(), crc(replacement)))
    }

    @Test fun rejects_truncated_or_missing_files() {
        val bytes = byteArrayOf(1, 2, 3)
        val file = temporary.newFile().apply { writeBytes(bytes.copyOf(2)) }
        assertFalse(NativeLibraryCache.matches(file, bytes.size.toLong(), crc(bytes)))
        assertFalse(NativeLibraryCache.matches(File(temporary.root, "absent.so"), 3, crc(bytes)))
    }

    @Test fun rejects_empty_and_unknown_zip_metadata() {
        val file = temporary.newFile()
        assertFalse(NativeLibraryCache.matches(file, 0, 0))
        file.writeBytes(byteArrayOf(1))
        assertFalse(NativeLibraryCache.matches(file, 1, -1))
    }
}
