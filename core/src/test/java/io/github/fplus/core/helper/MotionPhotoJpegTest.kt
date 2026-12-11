// Kotlin · MotionPhotoJpegTest.kt · JUnit 4 / JVM 11 · XMP 与封装边界回归
package io.github.fplus.core.helper

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Base64
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MotionPhotoJpegTest {
    @get:Rule val directory = TemporaryFolder()

    private fun still(name: String = "still.jpg"): File = directory.newFile(name).also {
        val jpeg = "/9j/4AAQSkZJRgABAgAAAQABAAD//gAQTGF2YzYwLjMxLjEwMgD/2wBDAAgEBAQEBAUFBQUFBQYGBgYGBgYGBgYGBgYHBwcICAgHBwcGBgcHCAgICAkJCQgICAgJCQoKCgwMCwsODg4RERT/xABNAAEBAAAAAAAAAAAAAAAAAAAABwEBAQEAAAAAAAAAAAAAAAAAAAQHEAEAAAAAAAAAAAAAAAAAAAAAEQEAAAAAAAAAAAAAAAAAAAAA/8AAEQgAHgAmAwEiAAIRAAMRAP/aAAwDAQACEQMRAD8AhwDQEoAAAAAAAAAD/9k="
        it.writeBytes(Base64.getDecoder().decode(jpeg))
    }

    // 合成最小盒仅用于定位与损坏单测；真视频的解码、时长和声道另由真机/ffprobe 验证。
    private fun boxes(): ByteArray = ByteArrayOutputStream().apply {
        val out = DataOutputStream(this)
        fun box(type: String, bytes: ByteArray) {
            out.writeInt(8 + bytes.size)
            out.writeBytes(type)
            out.write(bytes)
        }
        box("ftyp", byteArrayOf(105, 115, 111, 109, 0, 0, 0, 0))
        box("mdat", ByteArray(257) { (it and 255).toByte() })
        box("moov", byteArrayOf(0, 0, 0, 8, 102, 114, 101, 101))
    }.toByteArray()

    private fun track(): File = directory.newFile("clip.mp4").apply { writeBytes(boxes()) }
    private fun output(): File = File(directory.root, "MVIMG_20261211_201514MP.jpg")

    @Test fun layout_and_original_media_are_recoverable() {
        val pic = still(); val clip = track(); val dest = output()
        val result = MotionPhotoJpeg.write(pic, clip, dest)
        assertEquals(result, MotionPhotoJpeg.inspect(dest))
        assertEquals(-1L, result.timestamp_us)
        assertEquals(clip.length(), result.video_length)
        val all = dest.readBytes()
        assertArrayEquals(clip.readBytes(), all.copyOfRange(result.video_start.toInt(), all.size))
        val text = all.toString(Charsets.ISO_8859_1)
        val app1 = text.indexOf("http://ns.adobe.com/xap/1.0/\u0000") - 4
        assertTrue(app1 >= 2)
        val length = ((all[app1 + 2].toInt() and 255) shl 8) or (all[app1 + 3].toInt() and 255)
        val unchanged = all.copyOfRange(0, app1) + all.copyOfRange(app1 + 2 + length, result.video_start.toInt())
        assertArrayEquals(pic.readBytes(), unchanged)
        assertTrue(text.contains(" GCamera:MotionPhoto=\"1\""))
        assertTrue(text.contains(" GCamera:MicroVideoOffset=\"${clip.length()}\""))
        assertTrue(text.contains("Container:Directory"))
    }

    @Test fun keeps_unknown_still_time_and_independent_legacy_playback_anchor() {
        val clip = track()
        val layout = MotionPhotoJpeg.write(still(), clip, output(), legacy_timestamp_us = 0L)
        assertEquals(-1L, layout.timestamp_us)
        assertEquals(0L, layout.legacy_timestamp_us)
        assertEquals(layout, MotionPhotoJpeg.inspect(output()))
        val xml = output().readBytes().toString(Charsets.ISO_8859_1)
        assertTrue(xml.contains(" GCamera:MotionPhotoPresentationTimestampUs=\"-1\""))
        assertTrue(xml.contains(" GCamera:MicroVideoPresentationTimestampUs=\"0\""))
        assertArrayEquals(clip.readBytes(), output().readBytes().takeLast(clip.length().toInt()).toByteArray())
    }

    @Test fun preserves_supplied_presentation_timestamp() {
        MotionPhotoJpeg.write(still(), track(), output(), 730_000L)
        assertEquals(730_000L, MotionPhotoJpeg.inspect(output()).timestamp_us)
    }

    @Test fun rejects_truncated_jpeg_or_compound_input() {
        val pic = still(); val bytes = pic.readBytes(); val clip = track()
        pic.writeBytes(bytes.copyOf(bytes.size - 2))
        assertThrows(IOException::class.java) { MotionPhotoJpeg.write(pic, clip, output()) }
        pic.writeBytes(bytes + byteArrayOf(1, 2, 3))
        assertThrows(IOException::class.java) { MotionPhotoJpeg.write(pic, clip, output()) }
        assertFalse(output().exists())
    }

    @Test fun rejects_invalid_or_incomplete_mp4_before_publish() {
        val pic = still(); val clip = track()
        RandomAccessFile(clip, "rw").use { it.setLength(it.length() - 1) }
        assertThrows(IOException::class.java) { MotionPhotoJpeg.write(pic, clip, output()) }
        clip.writeText("not an mp4")
        assertThrows(IOException::class.java) { MotionPhotoJpeg.write(pic, clip, output()) }
        assertFalse(output().exists())
    }

    @Test fun refuses_truncated_or_extended_output() {
        val pic = still(); val clip = track(); val dest = output()
        val value = MotionPhotoJpeg.write(pic, clip, dest)
        RandomAccessFile(dest, "rw").use { it.setLength(value.video_start + value.video_length - 1) }
        assertThrows(IOException::class.java) { MotionPhotoJpeg.inspect(dest) }
        val other = File(directory.root, "otherMP.jpg")
        MotionPhotoJpeg.write(pic, clip, other)
        other.appendBytes(byteArrayOf(1))
        assertThrows(IOException::class.java) { MotionPhotoJpeg.inspect(other) }
    }

    @Test fun cancelled_assembly_does_not_publish_partial_or_overwrite() {
        val pic = still(); val clip = track(); val dest = output()
        assertThrows(IllegalStateException::class.java) {
            MotionPhotoJpeg.write(pic, clip, dest) { throw IllegalStateException("cancelled") }
        }
        assertFalse(dest.exists())
        dest.writeText("keep me")
        assertThrows(IOException::class.java) { MotionPhotoJpeg.write(pic, clip, dest) }
        assertEquals("keep me", dest.readText())
    }

    @Test fun keeps_existing_non_motion_xmp_and_updates_its_motion_flag() {
        val photo = still()
        val prior = """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"><rdf:Description xmlns:p="urn:project" xmlns:Camera="http://ns.google.com/photos/1.0/camera/" p:note="keep" Camera:MotionPhoto="0"/></rdf:RDF></x:xmpmeta>"""
        val payload = ("http://ns.adobe.com/xap/1.0/\u0000" + prior).toByteArray(Charsets.UTF_8)
        val bytes = photo.readBytes()
        photo.outputStream().use { raw ->
            DataOutputStream(raw).use { out ->
                out.write(bytes, 0, 2); out.writeShort(0xFFE1); out.writeShort(payload.size + 2)
                out.write(payload); out.write(bytes, 2, bytes.size - 2)
            }
        }
        MotionPhotoJpeg.write(photo, track(), output())
        val text = output().readBytes().toString(Charsets.ISO_8859_1)
        assertTrue(text.contains("p:note=\"keep\""))
        assertFalse(text.contains("Camera:MotionPhoto=\"0\""))
    }
}
