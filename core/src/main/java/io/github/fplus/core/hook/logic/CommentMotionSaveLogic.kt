// Kotlin · CommentMotionSaveLogic.kt · Android 7+ · 评论实况下载、检验与保存
package io.github.fplus.core.hook.logic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import com.freegang.extension.child
import com.freegang.extension.need
import com.freegang.ktutils.log.KLogCat
import com.freegang.ktutils.media.KMediaUtils
import com.freegang.ktutils.net.DownloadIntegrity
import com.freegang.ktutils.net.KHttpUtils
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.fplus.core.helper.CommentMedia
import io.github.fplus.core.helper.MotionPhotoJpeg
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal object CommentMotionSaveLogic {
    private const val TAG = "CommentMotionSave"
    private const val MAX_IMAGE_BYTES = 64L * 1024 * 1024
    private const val MAX_VIDEO_BYTES = 128L * 1024 * 1024
    private const val MAX_DECODE_PIXELS = 24_000_000L
    private val video_mimes = setOf("video/avc", "video/hevc", "video/av01")

    private data class RequestKey(val still: String, val video_id: String?, val video: String?)
    private data class VideoInfo(
        val mime: String,
        val width: Int,
        val height: Int,
        val duration_us: Long,
        val playback_start_us: Long,
        val has_audio: Boolean,
    )
    private val in_flight = ConcurrentHashMap.newKeySet<RequestKey>()

    fun save(hook: BaseHook, context: Context, media: CommentMedia) {
        val motion = media.motion ?: return
        val still_urls = (motion.origin_urls + media.image_urls).distinct()
        val first_still = still_urls.firstOrNull()
        if (first_still == null) {
            hook.showToast(context, "未获取到实况静态图片")
            return
        }
        val key = RequestKey(first_still, motion.video_id, motion.video_urls.firstOrNull())
        if (!in_flight.add(key)) return
        val token = UUID.randomUUID().toString()
        val app = context.applicationContext
        try {
            hook.launchIO {
                val scope = currentCoroutineContext()
                val checkpoint: () -> Unit = { scope.ensureActive() }
                val work = File(app.cacheDir, "freedom-motion-$token")
                try {
                    if (!work.mkdir()) throw IOException("无法创建实况临时目录")
                    hook.showToast(context, "正在保存实况照片…")
                    val still = download_first(still_urls, work, "still", MAX_IMAGE_BYTES, checkpoint, ::has_image)
                    if (still == null) {
                        hook.showToast(context, "实况静态图片下载失败")
                        return@launchIO
                    }
                    var info: VideoInfo? = null
                    val video = download_first(motion.video_urls, work, "motion", MAX_VIDEO_BYTES, checkpoint) { file ->
                        info = inspect_video(file, 0, file.length())
                        true
                    }
                    if (video == null || info == null) {
                        KLogCat.tagI(TAG, "动轨不可用；候选数=${motion.video_urls.size}")
                        SaveCommentNewLogic.publishDownloadedStill(hook, context, still, "当前实况视频无法获取，仅保存了静态图片")
                        return@launchIO
                    }
                    val original = checkNotNull(info)
                    val packed = File(work, "packed.jpg")
                    var converted = false
                    val layout = try {
                        val jpeg = if (is_jpeg(still)) still else {
                            converted = true
                            to_jpeg(still, File(work, "primary.jpg"))
                        }
                        val value = MotionPhotoJpeg.write(
                            jpeg, video, packed, legacy_timestamp_us = original.playback_start_us, checkpoint = checkpoint,
                        )
                        verify_photo(packed)
                        if (inspect_video(packed, value.video_start, value.video_length) != original) {
                            throw IOException("封装前后动轨信息不同")
                        }
                        value
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        KLogCat.tagI(TAG, "实况封装校验失败：${error.javaClass.simpleName}")
                        SaveCommentNewLogic.publishDownloadedStill(hook, context, still, "实况照片封装失败，仅保存了静态图片")
                        return@launchIO
                    }
                    publish(app, packed, output_name(), checkpoint)
                    KLogCat.tagI(TAG, "下载目录写入完成；原图转JPEG=$converted，动轨=${original.mime} ${original.width}x${original.height} ${original.duration_us}us，音轨=${original.has_audio}，动轨字节=${layout.video_length}，兼容播放起点=${original.playback_start_us}us")
                    hook.showToast(context, "实况照片保存成功")
                    if (ConfigV1.get().vibrate) hook.vibrate(context, 5L)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    KLogCat.tagI(TAG, "实况保存失败：${error.javaClass.simpleName}")
                    hook.showToast(context, "实况照片保存失败")
                } finally {
                    work.deleteRecursively()
                }
            }.invokeOnCompletion { in_flight.remove(key) }
        } catch (error: Exception) {
            in_flight.remove(key)
            hook.showToast(context, "实况保存任务启动失败")
        }
    }

    private fun download_first(
        urls: List<String>, work: File, stem: String, max_bytes: Long, checkpoint: () -> Unit,
        accept: (File) -> Boolean,
    ): File? {
        for ((index, url) in urls.distinct().take(4).withIndex()) {
            checkpoint()
            val file = KHttpUtils.download(url, File(work, "$stem-$index.source")) { read, total, failure ->
                if (failure == null) {
                    checkpoint()
                    if (total > max_bytes || read > max_bytes) throw IOException("实况资源超出处理上限")
                }
            }
            checkpoint()
            if (file == null) continue
            val valid = try {
                file.length() in 1L..max_bytes && accept(file)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (valid) return file
            file.delete()
        }
        return null
    }

    private fun has_image(file: File): Boolean = BitmapFactory.Options().let { bounds ->
        bounds.inJustDecodeBounds = true
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        bounds.outWidth > 0 && bounds.outHeight > 0 && bounds.outMimeType?.startsWith("image/") == true
    }

    private fun is_jpeg(file: File): Boolean = file.inputStream().use { it.read() == 0xFF && it.read() == 0xD8 }

    private fun verify_photo(file: File) {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0 || opts.outMimeType != "image/jpeg") {
            throw IOException("主图不能识别为 JPEG")
        }
        var factor = 1
        while ((opts.outWidth.toLong() / factor) * (opts.outHeight.toLong() / factor) > 2_000_000L) factor *= 2
        opts.inJustDecodeBounds = false
        opts.inSampleSize = factor
        val bitmap = BitmapFactory.decodeFile(file.absolutePath, opts) ?: throw IOException("主图无法解码")
        bitmap.recycle()
    }

    private fun to_jpeg(file: File, output: File): File {
        if (Build.VERSION.SDK_INT < 28) throw IOException("此系统不能全尺寸转换该静态格式")
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            val size = info.size
            if (size.width <= 0 || size.height <= 0 || size.width.toLong() * size.height > MAX_DECODE_PIXELS) {
                throw IOException("实况原图超出全尺寸转换上限")
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
        try {
            output.outputStream().buffered().use { stream ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 100, stream)) throw IOException("实况主图转码失败")
            }
        } finally {
            bitmap.recycle()
        }
        return output
    }

    private fun inspect_video(file: File, offset: Long, length: Long): VideoInfo {
        val extractor = MediaExtractor()
        try {
            file.inputStream().use { source -> extractor.setDataSource(source.fd, offset, length) }
            var video: VideoInfo? = null
            var audio = false
            for (index in 0 until extractor.trackCount) {
                val track = extractor.getTrackFormat(index)
                val mime = track.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && video == null) {
                    if (mime !in video_mimes) throw IOException("不支持的实况视频编码")
                    video = VideoInfo(mime, track.getInteger(MediaFormat.KEY_WIDTH), track.getInteger(MediaFormat.KEY_HEIGHT),
                        track.getLong(MediaFormat.KEY_DURATION), require_sample(extractor, index, playback = true), false)
                    if (video.width <= 0 || video.height <= 0 || video.duration_us <= 0) throw IOException("实况视频时长或尺寸无效")
                } else if (mime.startsWith("audio/")) {
                    if (audio || mime != "audio/mp4a-latm") throw IOException("实况音轨不符合 AAC 单轨格式")
                    val channels = track.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    val rate = track.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (channels !in 1..2 || rate !in setOf(44100, 48000, 96000)) throw IOException("实况 AAC 参数不兼容")
                    audio = true
                    require_sample(extractor, index)
                } else if (mime == "application/motionphoto-image-meta") {
                    throw IOException("原动轨已有需要配套时间戳的实况元数据")
                } else if (mime.startsWith("video/") && mime !in video_mimes) {
                    throw IOException("不支持的第二视频轨")
                }
            }
            return video?.copy(has_audio = audio) ?: throw IOException("MP4 没有可解析的视频轨")
        } finally {
            extractor.release()
        }
    }

    private fun require_sample(extractor: MediaExtractor, index: Int, playback: Boolean = false): Long {
        extractor.selectTrack(index)
        try {
            if (playback && extractor.sampleTrackIndex == index && extractor.sampleTime < 0) {
                extractor.seekTo(0, MediaExtractor.SEEK_TO_NEXT_SYNC)
            }
            val pts = extractor.sampleTime
            if (extractor.sampleTrackIndex != index || (playback && pts < 0)) throw IOException("实况媒体轨没有可用样本")
            return pts
        } finally {
            extractor.unselectTrack(index)
        }
    }

    private fun output_name(): String = "MVIMG_${SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())}" +
        "_${UUID.randomUUID().toString().take(8)}MP.jpg"

    /** 统一写入下载目录；与视频、图片等媒体共用 Download/Freedom 根目录，便于集中维护与清理。 */
    private fun publish(context: Context, packed: File, name: String, checkpoint: () -> Unit) {
        val dir = ConfigV1.getFreedomDir(context).child("picture").child("comment").need()
        val saved = DownloadIntegrity.save(packed.inputStream(), File(dir, name), packed.length()) { checkpoint() }
        KMediaUtils.notifyMediaUpdate(context, saved.absolutePath)
    }
}
