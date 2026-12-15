// Kotlin · CommentMotionSaveLogic.kt · Android 7+ · 评论实况下载、检验与相册发布
package io.github.fplus.core.hook.logic

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.freegang.ktutils.log.KLogCat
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
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

internal object CommentMotionSaveLogic {
    private const val TAG = "CommentMotionSave"
    private const val MAX_IMAGE_BYTES = 64L * 1024 * 1024
    private const val MAX_VIDEO_BYTES = 128L * 1024 * 1024
    private const val MAX_DECODE_PIXELS = 24_000_000L
    private const val ALBUM_SUBDIR = "Freedom/comment"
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
                    val written = if (Build.VERSION.SDK_INT >= 29) {
                        publish_media_store(app, packed, output_name(), checkpoint)
                    } else publish_legacy(app, packed, output_name(), checkpoint)
                    if (!written) throw IOException("相册未收录实况文件")
                    KLogCat.tagI(TAG, "相册写入完成；原图转JPEG=$converted，动轨=${original.mime} ${original.width}x${original.height} ${original.duration_us}us，音轨=${original.has_audio}，动轨字节=${layout.video_length}，兼容播放起点=${original.playback_start_us}us")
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
                } else {
                    KLogCat.tagI(TAG, "资源下载失败；阶段=$stem，候选=$index，类型=${failure.javaClass.simpleName}")
                }
            }
            checkpoint()
            if (file == null) {
                KLogCat.tagI(TAG, "资源下载未完成；阶段=$stem，候选=$index")
                continue
            }
            val valid = try {
                val length = file.length()
                if (length !in 1L..max_bytes) {
                    KLogCat.tagI(TAG, "资源长度拒绝；阶段=$stem，候选=$index，字节=$length，上限=$max_bytes")
                    false
                } else accept(file)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val reason = error.message?.takeIf { it in setOf(
                    "不支持的实况视频编码", "实况视频时长或尺寸无效", "实况音轨不符合 AAC 单轨格式",
                    "实况 AAC 参数不兼容", "原动轨已有需要配套时间戳的实况元数据", "不支持的第二视频轨",
                    "MP4 没有可解析的视频轨", "实况媒体轨没有可用样本",
                ) } ?: "系统媒体解析或字段不可用"
                KLogCat.tagI(TAG, "资源校验拒绝；阶段=$stem，候选=$index，类型=${error.javaClass.simpleName}，原因=$reason")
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
                KLogCat.tagI(TAG, "动轨轨道=$index，MIME=$mime，宽字段=${track.containsKey(MediaFormat.KEY_WIDTH)}，高字段=${track.containsKey(MediaFormat.KEY_HEIGHT)}，时长字段=${track.containsKey(MediaFormat.KEY_DURATION)}")
                if (mime.startsWith("video/") && video == null) {
                    if (mime !in video_mimes) throw IOException("不支持的实况视频编码")
                    video = VideoInfo(mime, track.getInteger(MediaFormat.KEY_WIDTH), track.getInteger(MediaFormat.KEY_HEIGHT),
                        track.getLong(MediaFormat.KEY_DURATION), require_sample(extractor, index, playback = true), false)
                    if (video.width <= 0 || video.height <= 0 || video.duration_us <= 0) throw IOException("实况视频时长或尺寸无效")
                } else if (mime.startsWith("audio/")) {
                    if (audio || mime != "audio/mp4a-latm") throw IOException("实况音轨不符合 AAC 单轨格式")
                    val channels = track.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    val rate = track.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    KLogCat.tagI(TAG, "动轨 AAC 参数；声道=$channels，采样率=$rate")
                    if (channels !in 1..2 || rate !in setOf(22050, 44100, 48000, 96000)) throw IOException("实况 AAC 参数不兼容")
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

    @RequiresApi(29)
    private fun publish_media_store(context: Context, packed: File, name: String, checkpoint: () -> Unit): Boolean {
        val resolver = context.contentResolver
        val length = packed.length()
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$ALBUM_SUBDIR/")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val row = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: throw IOException("无法创建相册条目")
        var published = false
        try {
            val descriptor = resolver.openFileDescriptor(row, "w") ?: throw IOException("无法写入相册条目")
            ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { out ->
                packed.inputStream().use { input ->
                    DownloadIntegrity.copyValidated(input, out, byteArrayOf(), length) { checkpoint() }
                }
                out.fd.sync()
            }
            val stored = resolver.openFileDescriptor(row, "r")?.use { it.statSize }
            if (stored != length) throw IOException("相册内的实况文件长度不一致")
            val actual_name = resolver.query(row, arrayOf(MediaStore.Images.Media.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
            if (actual_name != name) throw IOException("相册改写了实况文件名")
            checkpoint()
            published = resolver.update(row, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) == 1
            return published
        } finally {
            if (!published) runCatching { resolver.delete(row, null, null) }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun publish_legacy(context: Context, packed: File, name: String, checkpoint: () -> Unit): Boolean {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), ALBUM_SUBDIR)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("无法创建实况相册目录")
        val temp = File.createTempFile(".freedom-motion-", ".part", dir)
        val final = File(dir, name)
        var moved = false
        var indexed = false
        try {
            temp.outputStream().use { out ->
                packed.inputStream().use { input ->
                    DownloadIntegrity.copyValidated(input, out, byteArrayOf(), packed.length()) { checkpoint() }
                }
                out.fd.sync()
            }
            checkpoint()
            if (final.exists() || !temp.renameTo(final)) throw IOException("无法发布实况照片")
            moved = true
            indexed = withTimeoutOrNull(10_000) {
                suspendCancellableCoroutine<Boolean> { continuation ->
                    MediaScannerConnection.scanFile(context, arrayOf(final.absolutePath), arrayOf("image/jpeg")) { _, uri ->
                        if (continuation.isActive) continuation.resume(uri != null)
                    }
                }
            } == true
            return indexed
        } finally {
            temp.delete()
            if (moved && !indexed) final.delete()
        }
    }
}
