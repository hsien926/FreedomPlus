// Kotlin · HeifEmojiTimeline.kt · JVM 11 / Android API 24+ · 验证 HEVC 图像序列与播放时间
package io.github.fplus.core.hook.logic

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

internal object HeifEmojiTimeline {
    const val MAX_INPUT_BYTES = 64L * 1024 * 1024
    const val MAX_GIF_BYTES = 128L * 1024 * 1024
    private const val MAX_FRAMES = 600
    private const val MAX_FRAME_PIXELS = 1_048_576L
    private const val MAX_DECODE_PIXELS = 96_000_000L
    private const val MAX_ALPHA_PIXELS = 64L * 1024 * 1024
    private const val MAX_US = 120_000_000L
    private val sequence_brands = setOf("msf1", "hevc", "hevx")
    private val alpha_types = setOf("urn:mpeg:hevc:2015:auxid:1", "urn:mpeg:mpegB:cicp:systems:auxiliary:alpha")

    data class Track(val id: Long, val width: Int, val height: Int, val pts_us: LongArray, val durations_us: LongArray)
    data class Plan(
        val primary: Track, val alpha: Track?, val premultiplied: Boolean,
        val delays_cs: IntArray, val repeat: Int, val repeat_explicit: Boolean,
    )

    /** 无时间轨的静态 HEIF/图像集合返回 null；声明动画但结构不完整时报告错误。 */
    fun inspect(file: File): Plan? = RandomAccessFile(file, "r").use { input -> Reader(input).inspect() }

    fun gif_delays(durations_us: LongArray): IntArray {
        require(durations_us.isNotEmpty() && durations_us.all { it in 1..MAX_US })
        val total_cs = ((durations_us.sum() + 5_000) / 10_000).coerceAtLeast(durations_us.size.toLong())
        var elapsed = 0L
        var written = 0L
        return IntArray(durations_us.size) { index ->
            elapsed += durations_us[index]
            val remaining = durations_us.lastIndex - index
            val next = ((elapsed + 5_000) / 10_000).coerceIn(written + 1, total_cs - remaining)
            (next - written).toInt().also { written = next; require(it in 1..65535) }
        }
    }

    private data class Box(val type: String, val body: Long, val end: Long) { val length get() = end - body }
    private data class TrackBoxes(val track: Box, val mdia: List<Box>, val handler: String)
    private data class TimedTrack(
        val model: Track, val aux_type: String?, val alpha_targets: List<Long>, val prem_targets: List<Long>,
        val edit: Box?, val movie_duration: Long, val media_scale: Long, val base_ticks: Long, val cycle_ticks: Long,
    )

    private class Reader(private val file: RandomAccessFile) {
        private var box_count = 0

        fun inspect(): Plan? {
            check_file(file.length() in 16..MAX_INPUT_BYTES, "HEIF 文件长度超出限制")
            val root = children(0, file.length())
            val ftyp = root.one("ftyp") ?: return null
            check_file(ftyp.length in 8L..1024L && (ftyp.length - 8) % 4 == 0L, "HEIF ftyp 格式无效")
            file.seek(ftyp.body)
            val brands = mutableSetOf(fourcc())
            file.readInt()
            while (file.filePointer < ftyp.end) brands.add(fourcc())
            val declared = brands.any { it in sequence_brands }
            val movie_box = root.one("moov")
            if (movie_box == null) {
                check_file(!declared, "声明的 HEIF 图像序列缺少时间轨")
                return null
            }
            val movie = children(movie_box)
            val tracks = movie.filter { it.type == "trak" }.map { track ->
                val media = children(children(track).required("mdia"))
                val handler = media.required("hdlr")
                check_file(handler.length >= 24, "HEIF 轨道类型截断")
                file.seek(handler.body + 8)
                TrackBoxes(track, media, fourcc())
            }
            val pictures = tracks.filter { it.handler == "pict" || (declared && it.handler == "vide") }
            if (pictures.isEmpty()) {
                check_file(!declared, "未找到 HEIF 动画图像轨")
                return null
            }
            check_file(root.any { it.type == "mdat" } && root.none { it.type == "moof" }, "未找到连续的 HEIF 媒体数据")
            val visuals = (pictures + tracks.filter { it.handler == "auxv" }).map(::timed_track)
            val primary_candidates = visuals.filter { it.alpha_targets.isEmpty() && it.aux_type == null }
            val primary = primary_candidates.singleOrNull() ?: throw IOException("HEIF 主动画轨不唯一")
            val main = primary.model
            if (main.pts_us.size <= 1) return null
            val auxiliary = visuals.filter { it !== primary }
            val alpha = if (auxiliary.isEmpty()) null else auxiliary.singleOrNull()?.takeIf {
                it.aux_type in alpha_types && it.alpha_targets == listOf(main.id)
            } ?: throw IOException("未识别的 HEIF 辅助图像轨，无法无损保留透明背景")
            if (alpha != null) {
                check_file(alpha.model.width == main.width && alpha.model.height == main.height &&
                    alpha.model.pts_us.contentEquals(main.pts_us) && alpha.model.durations_us.contentEquals(main.durations_us),
                    "透明帧和主帧的尺寸或播放时间不一致")
                check_file(main.width.toLong() * main.height * main.pts_us.size <= MAX_ALPHA_PIXELS, "透明序列超过缓存上限")
            }
            check_file(primary.prem_targets.isEmpty() || primary.prem_targets == listOfNotNull(alpha?.model?.id), "未知的 HEIF 预乘透明轨")
            val loop = repetition(movie, primary)
            if (alpha?.edit != null) check_file(repetition(movie, alpha) == loop, "透明序列的循环配置不一致")
            return Plan(main, alpha?.model, primary.prem_targets.isNotEmpty(), gif_delays(main.durations_us), loop.first, loop.second)
        }

        private fun timed_track(b: TrackBoxes): TimedTrack {
            val header = children(b.track)
            val tkhd = header.required("tkhd")
            val version = full_version(tkhd)
            check_file(tkhd.length >= if (version == 0) 84 else 96, "HEIF tkhd 截断")
            file.seek(tkhd.body + if (version == 0) 12 else 20)
            val id = u32()
            check_file(id > 0, "HEIF 轨道 ID 无效")
            file.readInt()
            val duration = if (version == 0) u32().let { if (it == 0xffffffffL) -1 else it } else file.readLong()
            check_file(duration >= -1, "HEIF 轨道时长无效")
            val mdhd = b.mdia.required("mdhd")
            val scale = timescale(mdhd)
            val stbl = children(children(b.mdia.required("minf")).required("stbl"))
            val stsd = stbl.required("stsd")
            check_file(stsd.length >= 8 && full_version(stsd) == 0, "无效的 HEIF 样本描述")
            file.seek(stsd.body + 4)
            check_file(u32() == 1L, "不支持在同一 HEIF 轨内切换图像描述")
            val description = children(stsd.body + 8, stsd.end).singleOrNull()
                ?: throw IOException("HEIF 样本描述数量不符")
            check_file(description.type in setOf("hvc1", "hev1") && description.length >= 78, "不支持的 HEIF 序列编码")
            file.seek(description.body + 24)
            val width = file.readUnsignedShort()
            val height = file.readUnsignedShort()
            val pixels = width.toLong() * height
            check_file(pixels in 1..MAX_FRAME_PIXELS, "HEIF 帧尺寸超过处理上限")
            val codec = children(description.body + 78, description.end)
            check_file(codec.required("hvcC").length >= 23, "HEIF 缺少有效 HEVC 配置")
            val auxiliary = codec.one("auxi")?.let { entry ->
                check_file(entry.length in 6..256 && full_version(entry) == 0, "无效的 HEIF 辅助图像类型")
                file.seek(entry.body + 4)
                val bytes = ByteArray((entry.length - 4).toInt()).also(file::readFully)
                val end = bytes.indexOf(0)
                check_file(end > 0, "HEIF 辅助图像类型未结束")
                bytes.copyOf(end).toString(Charsets.US_ASCII)
            }
            val count = samples(stbl.required("stsz"))
            check_file(pixels * count <= MAX_DECODE_PIXELS, "HEIF 动画总像素超过处理上限")
            val delta = runs(stbl.required("stts"), count, composition = false)
            val comp = stbl.one("ctts")?.let { runs(it, count, composition = true) } ?: LongArray(count)
            var dts = 0L
            val ordered = List(count) { idx ->
                (dts + comp[idx] to delta[idx]).also { dts += delta[idx] }
            }.sortedBy { it.first }
            val base = ordered.first().first
            val pts = LongArray(count) { to_us(ordered[it].first, scale) }
            val durations = LongArray(count) { index ->
                val end = if (index < count - 1) pts[index + 1] else to_us(ordered[index].first + ordered[index].second, scale)
                (end - pts[index]).also { check_file(it in 1..MAX_US, "HEIF 显示时间不递增或超长") }
            }
            check_file(durations.sum() <= MAX_US, "HEIF 动画超过时长上限")
            val refs = header.one("tref")?.let(::children).orEmpty()
            return TimedTrack(Track(id, width, height, pts, durations), auxiliary, refs.ids("auxl"), refs.ids("prem"),
                header.one("edts")?.let { children(it).one("elst") }, duration, scale, base,
                ordered.last().let { it.first + it.second - base })
        }

        private fun repetition(movie: List<Box>, track: TimedTrack): Pair<Int, Boolean> {
            // 本次真实表情没有循环元数据；缺省按表情的播放习惯循环，不假称文件内声明无限循环。
            val edit = track.edit ?: return 0 to false
            val version = full_version(edit)
            val movie_scale = timescale(movie.required("mvhd"))
            file.seek(edit.body)
            val flags = file.readInt() and 0x00ffffff
            check_file(flags and 1 == flags && edit.length == if (version == 0) 20L else 28L, "不支持的 HEIF 编辑表")
            check_file(u32() == 1L, "不支持多段 HEIF 编辑时间线")
            val segment = if (version == 0) u32() else file.readLong()
            val media_time = if (version == 0) file.readInt().toLong() else file.readLong()
            check_file(file.readInt() == 0x10000 && segment > 0 && media_time == track.base_ticks &&
                within_rounding(segment, movie_scale, track.cycle_ticks, track.media_scale), "不支持裁切或变速的 HEIF 编辑时间线")
            if (flags == 0) return -1 to true
            if (track.movie_duration == -1L) return 0 to true
            check_file(track.movie_duration >= segment && track.movie_duration % segment == 0L, "HEIF 循环末尾含不完整动画")
            val repetitions = track.movie_duration / segment - 1
            check_file(repetitions <= 65535, "HEIF 循环次数超出 GIF 范围")
            return (if (repetitions == 0L) -1 else repetitions.toInt()) to true
        }

        private fun within_rounding(a: Long, a_scale: Long, b: Long, b_scale: Long): Boolean {
            if (a < 1 || a > a_scale * 120 || b < 1 || b > b_scale * 120) return false
            return kotlin.math.abs(to_us(a, a_scale) - to_us(b, b_scale)) <= 1_000_000 / a_scale + 1
        }

        private fun samples(box: Box): Int {
            check_file(box.length >= 12 && full_version(box) == 0, "无效的 HEIF stsz")
            file.seek(box.body + 4)
            val fixed = u32()
            val count = u32()
            check_file(count in 1L..MAX_FRAMES.toLong(), "HEIF 帧数超过处理上限")
            check_file(box.length == 12 + (if (fixed == 0L) count * 4 else 0), "HEIF 样本大小表不完整")
            if (fixed == 0L) repeat(count.toInt()) { check_file(u32() in 1..MAX_INPUT_BYTES, "无效的 HEIF 样本大小") }
            else check_file(fixed in 1..MAX_INPUT_BYTES, "无效的 HEIF 样本大小")
            return count.toInt()
        }

        private fun runs(box: Box, count: Int, composition: Boolean): LongArray {
            check_file(box.length >= 8, "HEIF 帧时间表截断")
            val version = full_version(box)
            check_file(composition || version == 0, "HEIF 帧时间表版本无效")
            file.seek(box.body + 4)
            val rows = u32()
            check_file(rows in 1L..count.toLong() && box.length == 8 + rows * 8, "HEIF 帧时间表长度不符")
            val result = LongArray(count)
            var offset = 0
            repeat(rows.toInt()) {
                val run = u32()
                val value = if (composition && version == 1) file.readInt().toLong() else u32()
                check_file(run in 1L..(count - offset).toLong() && (composition || value > 0), "HEIF 帧时间表条目无效")
                result.fill(value, offset, offset + run.toInt())
                offset += run.toInt()
            }
            check_file(offset == count, "HEIF 样本数和帧时间表不一致")
            return result
        }

        private fun timescale(box: Box): Long {
            val index = if (full_version(box) == 0) 12 else 20
            check_file(box.length >= index + 4L, "HEIF 时间单位缺失")
            file.seek(box.body + index)
            return u32().also { check_file(it > 0, "HEIF 时间单位无效") }
        }

        private fun to_us(ticks: Long, scale: Long): Long = (ticks / scale) * 1_000_000 + ((ticks % scale) * 1_000_000) / scale

        private fun List<Box>.ids(name: String): List<Long> = one(name)?.let { box ->
            check_file(box.length in 4L..32L && box.length % 4 == 0L, "无效的 HEIF 轨道关联")
            file.seek(box.body)
            List((box.length / 4).toInt()) { u32() }
        }.orEmpty()

        private fun List<Box>.one(type: String): Box? = filter { it.type == type }.let {
            check_file(it.size <= 1, "HEIF $type 重复")
            it.firstOrNull()
        }

        private fun List<Box>.required(type: String): Box = one(type) ?: throw IOException("HEIF 缺少 $type")
        private fun children(parent: Box): List<Box> = children(parent.body, parent.end)
        private fun children(start: Long, end: Long): List<Box> = buildList {
            var at = start
            while (at < end) {
                check_file(++box_count <= 4096 && end - at >= 8, "HEIF 容器结构越界")
                file.seek(at)
                val short_size = u32()
                val type = fourcc()
                var header = 8L
                val size = when (short_size) {
                    0L -> end - at
                    1L -> {
                        check_file(end - at >= 16, "HEIF 扩展盒头截断")
                        header = 16L
                        file.readLong()
                    }
                    else -> short_size
                }
                if (type == "uuid") header += 16L
                check_file(size in header..(end - at), "HEIF $type 跨越父盒")
                add(Box(type, at + header, at + size))
                at += size
            }
        }

        private fun full_version(box: Box): Int {
            check_file(box.length >= 4, "HEIF 扩展头截断")
            file.seek(box.body)
            return file.readUnsignedByte().also { check_file(it <= 1, "不支持的 HEIF ${box.type} 版本") }
        }

        private fun u32() = file.readInt().toLong() and 0xffffffffL
        private fun fourcc() = ByteArray(4).also(file::readFully).toString(Charsets.US_ASCII)
    }

    private fun check_file(ok: Boolean, message: String) { if (!ok) throw IOException(message) }
}
