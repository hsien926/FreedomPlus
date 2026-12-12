// Kotlin · MotionPhotoJpeg.kt · JVM 11 / Android 7+ · Motion Photo 1.0 JPEG 封装与校验
package io.github.fplus.core.helper

import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.io.StringReader
import java.io.StringWriter
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource

internal object MotionPhotoJpeg {
    private const val CAMERA = "http://ns.google.com/photos/1.0/camera/"
    private const val CONTAINER = "http://ns.google.com/photos/1.0/container/"
    private const val ITEM = "http://ns.google.com/photos/1.0/container/item/"
    private const val RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
    private val xmp_header = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
    private val extended_header = "http://ns.adobe.com/xmp/extension/\u0000".toByteArray(Charsets.US_ASCII)
    private val camera_fields = listOf(
        "MotionPhoto", "MotionPhotoVersion", "MotionPhotoPresentationTimestampUs", "MicroVideo",
        "MicroVideoVersion", "MicroVideoOffset", "MicroVideoPresentationTimestampUs",
    )

    data class Layout(val video_start: Long, val video_length: Long, val timestamp_us: Long, val legacy_timestamp_us: Long?)
    private data class Segment(val start: Long, val end: Long, val xml: ByteArray)
    private data class Jpeg(val end: Long, val insert_at: Long, val xmp: Segment?)

    fun write(
        jpeg: File,
        mp4: File,
        output: File,
        timestamp_us: Long = -1,
        legacy_timestamp_us: Long = timestamp_us,
        checkpoint: () -> Unit = {},
    ): Layout {
        expect(timestamp_us >= -1 && legacy_timestamp_us >= -1, "实况时间戳无效")
        val source = scan_jpeg(jpeg, checkpoint)
        expect(source.end == jpeg.length(), "原图含附加数据，不能作为单层 JPEG 重新封装")
        val video_size = mp4.length()
        check_mp4(mp4, 0, video_size)
        val xmp = xmp_packet(source.xmp?.xml, video_size, timestamp_us, legacy_timestamp_us)
        val payload = xmp_header + xmp
        expect(payload.size <= 65533, "XMP 超过 JPEG APP1 长度限制")
        if (!output.createNewFile()) throw IOException("实况输出已存在")
        var success = false
        try {
            output.outputStream().buffered().use { out ->
                RandomAccessFile(jpeg, "r").use { still ->
                    val start = source.xmp?.start ?: source.insert_at
                    val end = source.xmp?.end ?: start
                    copy(still, out, 0, start, checkpoint)
                    out.write(0xFF); out.write(0xE1)
                    val length = payload.size + 2
                    out.write(length ushr 8); out.write(length and 0xFF)
                    out.write(payload)
                    copy(still, out, end, source.end - end, checkpoint)
                }
                RandomAccessFile(mp4, "r").use { video -> copy(video, out, 0, video_size, checkpoint) }
            }
            val result = inspect(output, checkpoint)
            expect(result.video_length == video_size && result.timestamp_us == timestamp_us &&
                result.legacy_timestamp_us == legacy_timestamp_us, "封装后 XMP 数据不一致")
            verify_tail(output, result.video_start, mp4, video_size, checkpoint)
            success = true
            return result
        } finally {
            if (!success) output.delete()
        }
    }

    fun inspect(file: File, checkpoint: () -> Unit = {}): Layout {
        val jpeg = scan_jpeg(file, checkpoint)
        val xmp = jpeg.xmp ?: throw IOException("实况图片没有 XMP")
        val doc = parse_xmp(xmp.xml)
        val desc = description(doc)
        val timestamp = desc.getAttributeNS(CAMERA, "MotionPhotoPresentationTimestampUs").toLongOrNull()
            ?: throw IOException("实况时间戳缺失")
        expect(desc.getAttributeNS(CAMERA, "MotionPhoto") == "1" &&
            desc.getAttributeNS(CAMERA, "MotionPhotoVersion") == "1" && timestamp >= -1, "实况标记无效")
        val directory = doc.getElementsByTagNameNS(CONTAINER, "Directory")
        expect(directory.length == 1, "实况媒体目录缺失或重复")
        val sequence = elements(directory.item(0) as Element).singleOrNull()
            ?: throw IOException("实况媒体目录结构无效")
        expect(sequence.namespaceURI == RDF && sequence.localName == "Seq", "实况媒体目录顺序无效")
        val rows = elements(sequence)
        expect(rows.size == 2, "实况媒体目录不是两项")
        val items = rows.map { row ->
            expect(row.namespaceURI == RDF && row.localName == "li", "实况媒体目录项无效")
            val item = elements(row).singleOrNull() ?: throw IOException("实况媒体项缺失")
            expect(item.namespaceURI == CONTAINER && item.localName == "Item", "实况媒体项无效")
            item
        }
        val primary = items[0]
        val video = items[1]
        expect(primary.getAttributeNS(ITEM, "Semantic") == "Primary" &&
            primary.getAttributeNS(ITEM, "Mime") == "image/jpeg" &&
            primary.getAttributeNS(ITEM, "Length") == "0" && primary.getAttributeNS(ITEM, "Padding") == "0" &&
            video.getAttributeNS(ITEM, "Semantic") == "MotionPhoto" && video.getAttributeNS(ITEM, "Mime") == "video/mp4",
            "实况媒体类型或顺序无效")
        val size = video.getAttributeNS(ITEM, "Length").toLongOrNull() ?: throw IOException("实况动轨长度缺失")
        expect(size > 0 && file.length() - jpeg.end == size, "实况动轨长度与 JPEG 边界不符")
        val legacy = desc.getAttributeNS(CAMERA, "MicroVideoOffset")
        expect(legacy.isEmpty() || legacy.toLongOrNull() == size, "旧版实况偏移与标准目录不符")
        val legacy_time = if (desc.hasAttributeNS(CAMERA, "MicroVideoPresentationTimestampUs")) {
            desc.getAttributeNS(CAMERA, "MicroVideoPresentationTimestampUs").toLongOrNull()?.takeIf { it >= -1 }
                ?: throw IOException("兼容播放时间戳无效")
        } else null
        check_mp4(file, jpeg.end, size)
        return Layout(jpeg.end, size, timestamp, legacy_time)
    }

    private fun parse_xmp(bytes: ByteArray): Document {
        val xml = bytes.toString(Charsets.UTF_8).trimEnd('\u0000')
        expect(!xml.contains("<!DOCTYPE", ignoreCase = true), "不接受带文档类型的 XMP")
        return try {
            val builder = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isExpandEntityReferences = false
            }.newDocumentBuilder()
            builder.setEntityResolver { _, _ -> throw IOException("不解析外部 XMP 实体") }
            builder.parse(InputSource(StringReader(xml)))
        } catch (error: Exception) {
            throw IOException("无法解析 JPEG 的 XMP", error)
        }
    }

    private fun elements(parent: Element): List<Element> = (0 until parent.childNodes.length)
        .mapNotNull { parent.childNodes.item(it) as? Element }

    private fun description(doc: Document): Element {
        val root = doc.getElementsByTagNameNS(RDF, "RDF").item(0) as? Element
            ?: throw IOException("XMP 缺少 RDF")
        return elements(root).firstOrNull { it.namespaceURI == RDF && it.localName == "Description" }
            ?: throw IOException("XMP 缺少 RDF 描述")
    }

    private fun xmp_packet(previous: ByteArray?, length: Long, time: Long, legacy_time: Long): ByteArray {
        val empty = """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="$RDF"><rdf:Description rdf:about=""/></rdf:RDF></x:xmpmeta>"""
        val doc = parse_xmp(previous ?: empty.toByteArray(Charsets.UTF_8))
        expect(doc.getElementsByTagNameNS(CONTAINER, "Directory").length == 0, "不覆盖原图的复合媒体目录")
        val desc = description(doc)
        val all = doc.getElementsByTagName("*")
        for (i in all.length - 1 downTo 0) {
            val element = all.item(i) as Element
            for (field in camera_fields) element.removeAttributeNS(CAMERA, field)
            if (element.namespaceURI == CAMERA && element.localName in camera_fields) {
                element.parentNode.removeChild(element)
            }
        }
        for ((prefix, ns) in listOf("rdf" to RDF, "GCamera" to CAMERA,
            "Container" to CONTAINER, "Item" to ITEM)) {
            desc.setAttributeNS(XMLConstants.XMLNS_ATTRIBUTE_NS_URI, "xmlns:$prefix", ns)
        }
        // GCamera 与 Camera 使用同一标准命名空间；此字面前缀兼容小米相册。
        desc.setAttributeNS(CAMERA, "GCamera:MotionPhoto", "1")
        desc.setAttributeNS(CAMERA, "GCamera:MotionPhotoVersion", "1")
        desc.setAttributeNS(CAMERA, "GCamera:MotionPhotoPresentationTimestampUs", time.toString())
        // 小米相册还要求可用的旧版播放锚点；它不是主图对应帧时间。
        desc.setAttributeNS(CAMERA, "GCamera:MicroVideo", "1")
        desc.setAttributeNS(CAMERA, "GCamera:MicroVideoVersion", "1")
        desc.setAttributeNS(CAMERA, "GCamera:MicroVideoOffset", length.toString())
        desc.setAttributeNS(CAMERA, "GCamera:MicroVideoPresentationTimestampUs", legacy_time.toString())
        val directory = doc.createElementNS(CONTAINER, "Container:Directory").also { desc.appendChild(it) }
        val sequence = doc.createElementNS(RDF, "rdf:Seq").also { directory.appendChild(it) }
        fun add(semantic: String, mime: String, size: Long) {
            val row = doc.createElementNS(RDF, "rdf:li").also { sequence.appendChild(it) }
            row.setAttributeNS(RDF, "rdf:parseType", "Resource")
            val entry = doc.createElementNS(CONTAINER, "Container:Item").also { row.appendChild(it) }
            entry.setAttributeNS(ITEM, "Item:Semantic", semantic)
            entry.setAttributeNS(ITEM, "Item:Mime", mime)
            entry.setAttributeNS(ITEM, "Item:Length", size.toString())
            if (semantic == "Primary") entry.setAttributeNS(ITEM, "Item:Padding", "0")
        }
        add("Primary", "image/jpeg", 0)
        add("MotionPhoto", "video/mp4", length)
        return try {
            val result = StringWriter()
            TransformerFactory.newInstance().newTransformer().apply {
                setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "yes")
                setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            }.transform(DOMSource(doc), StreamResult(result))
            result.toString().toByteArray(Charsets.UTF_8)
        } catch (error: Exception) {
            throw IOException("无法写入 Motion Photo XMP", error)
        }
    }

    private fun scan_jpeg(file: File, checkpoint: () -> Unit): Jpeg {
        BufferedInputStream(file.inputStream(), 65536).use { input ->
            var offset = 0L
            fun read(): Int {
                val b = input.read()
                if (b < 0) throw EOFException("JPEG 在结束标记前截断")
                offset++
                if ((offset and 65535L) == 0L) checkpoint()
                return b
            }
            expect(read() == 0xFF && read() == 0xD8, "主图不是 JPEG")
            var insert = 2L
            var header = true
            var frame = false
            var scan = false
            var entropy = false
            var xmp: Segment? = null
            while (true) {
                if (entropy) {
                    while (read() != 0xFF) Unit
                } else {
                    expect(read() == 0xFF, "JPEG 分段标记无效")
                }
                var start = offset - 1
                var marker = read()
                while (marker == 0xFF) { start = offset - 1; marker = read() }
                if (entropy && (marker == 0 || marker in 0xD0..0xD7 || marker == 1)) continue
                entropy = false
                if (marker == 0xD9) {
                    expect(frame && scan, "JPEG 缺少图像帧或扫描数据")
                    return Jpeg(offset, insert, xmp)
                }
                expect(marker in 0xC0..0xFE && marker !in 0xD0..0xD8, "JPEG 分段类型无效")
                val length = (read() shl 8) or read()
                expect(length >= 2, "JPEG 分段长度无效")
                if (marker == 0xE1) {
                    val data = ByteArray(length - 2) { read().toByte() }
                    expect(!starts_with(data, extended_header), "暂不改写扩展 XMP JPEG")
                    if (starts_with(data, xmp_header)) {
                        expect(xmp == null, "JPEG 中存在重复 XMP")
                        xmp = Segment(start, offset, data.copyOfRange(xmp_header.size, data.size))
                    }
                } else repeat(length - 2) { read() }
                if (header && (marker == 0xE0 || marker == 0xE1)) insert = offset else header = false
                if (marker in 0xC0..0xCF && marker !in listOf(0xC4, 0xC8, 0xCC)) frame = true
                if (marker == 0xDA) { scan = true; entropy = true }
            }
        }
    }

    private fun starts_with(data: ByteArray, prefix: ByteArray): Boolean =
        data.size >= prefix.size && prefix.indices.all { data[it] == prefix[it] }

    private fun check_mp4(file: File, offset: Long, size: Long) {
        expect(offset >= 0 && size >= 24 && offset <= file.length() && size <= file.length() - offset, "MP4 长度无效")
        RandomAccessFile(file, "r").use { input ->
            val end = offset + size
            var next = offset
            var count = 0
            var data = false
            var metadata = false
            while (next < end) {
                expect(++count <= 16384 && end - next >= 8, "MP4 盒头截断或数量异常")
                input.seek(next)
                val short_size = input.readInt().toLong() and 0xFFFFFFFFL
                val type = input.readInt()
                val header = if (short_size == 1L) 16 else 8
                expect(end - next >= header, "MP4 长度字段截断")
                val length = when (short_size) {
                    1L -> input.readLong()
                    0L -> end - next
                    else -> short_size
                }
                expect(length >= header && length <= end - next, "MP4 盒长度越界")
                if (count == 1) {
                    expect(type == 0x66747970 && length >= header + 8 && input.readInt() != 0x71742020, "动轨不是 MP4")
                }
                if (type == 0x6D646174 && length > header) data = true
                if (type == 0x6D6F6F76 && length > header) metadata = true
                next += length
            }
            expect(data && metadata, "MP4 缺少媒体或轨道索引")
        }
    }

    private fun copy(input: RandomAccessFile, out: OutputStream, start: Long, size: Long, checkpoint: () -> Unit) {
        input.seek(start)
        val buffer = ByteArray(65536)
        var remaining = size
        while (remaining > 0) {
            checkpoint()
            val count = minOf(buffer.size.toLong(), remaining).toInt()
            input.readFully(buffer, 0, count)
            out.write(buffer, 0, count)
            remaining -= count
        }
    }

    private fun verify_tail(output: File, start: Long, source: File, size: Long, checkpoint: () -> Unit) {
        RandomAccessFile(output, "r").use { packed ->
            RandomAccessFile(source, "r").use { original ->
                packed.seek(start)
                val a = ByteArray(65536)
                val b = ByteArray(65536)
                var remaining = size
                while (remaining > 0) {
                    checkpoint()
                    val count = minOf(a.size.toLong(), remaining).toInt()
                    packed.readFully(a, 0, count)
                    original.readFully(b, 0, count)
                    for (i in 0 until count) expect(a[i] == b[i], "封装改变了原动轨数据")
                    remaining -= count
                }
            }
        }
    }

    private fun expect(value: Boolean, message: String) {
        if (!value) throw IOException(message)
    }
}
