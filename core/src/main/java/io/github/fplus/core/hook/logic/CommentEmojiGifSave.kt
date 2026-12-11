// Kotlin · CommentEmojiGifSave.kt · Android API 24+ · 评论表情原生保存/HEIF 转 GIF
package io.github.fplus.core.hook.logic

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import com.freegang.extension.child
import com.freegang.extension.need
import com.freegang.ktutils.io.FileKind
import com.freegang.ktutils.io.KFileUtils
import com.freegang.ktutils.log.KLogCat
import com.freegang.ktutils.media.KMediaUtils
import com.freegang.ktutils.net.DownloadIntegrity
import com.freegang.ktutils.net.KHttpUtils
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.fplus.core.config.EmojiAnimateFormat
import io.github.fplus.core.hook.logic.gif.EmojiGifEncoder
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

internal object CommentEmojiGifSave {
    private const val TAG = "CommentEmojiGifSave"
    private const val MAX_WAITING = 4
    private val waiting = ConcurrentHashMap.newKeySet<String>()
    private val encoding_slot = Semaphore(1)

    fun start(hook: BaseHook, context: Context, url: String, preference: EmojiAnimateFormat) {
        if (url in waiting) {
            hook.showToast(context, "该表情正在保存")
            return
        }
        if (waiting.size >= MAX_WAITING) {
            hook.showToast(context, "表情保存任务较多，请稍后重试")
            return
        }
        if (!waiting.add(url)) return
        val app = context.applicationContext
        try {
            hook.launchIO {
                val scope = currentCoroutineContext()
                val checkpoint: () -> Unit = { scope.ensureActive() }
                encoding_slot.withPermit {
                    val token = UUID.randomUUID().toString()
                    val work = File(app.cacheDir, "freedom-emoji-$token")
                    var stage = "准备缓存"
                    fun record_stage(value: String) { stage = value }
                    try {
                        if (!work.mkdir()) throw IOException("无法创建表情临时目录")
                        hook.showToast(context, "正在保存表情…")
                        record_stage("下载")
                        val source = KHttpUtils.download(url, File(work, "source.bin")) { read, total, failure ->
                            if (failure == null) {
                                checkpoint()
                                if (read > HeifEmojiTimeline.MAX_INPUT_BYTES || total > HeifEmojiTimeline.MAX_INPUT_BYTES) {
                                    throw IOException("表情原文件超过处理上限")
                                }
                            }
                        } ?: throw IOException("未收到完整的表情文件")
                        checkpoint()
                        if (source.length() !in 1L..HeifEmojiTimeline.MAX_INPUT_BYTES) throw IOException("表情原文件超过处理上限")
                        val kind = KFileUtils.getFileKind(source)
                        record_stage("验证源媒体")
                        val plan = if (kind == FileKind.HEIC) HeifEmojiTimeline.inspect(source) else null
                        val result = if (plan != null || kind == FileKind.GIF) {
                            record_stage(if (plan != null) "解码或编码动画" else "验证原生 GIF")
                            val gif = if (plan != null) encode(source, plan, work, checkpoint) else source
                            val info = EmojiGifCheck.inspect(gif, checkpoint)
                            if (plan != null) verify_plan(info, plan)
                            record_stage("发布相册")
                            val name = "Emoji_${System.currentTimeMillis()}_${token.take(8)}.gif"
                            publish_gif(app, gif, name, checkpoint)
                            KLogCat.tagI(TAG, "GIF 已发布；来源=${if (plan != null) "HEIF" else "GIF"}，文件=$name，尺寸=${info.width}x${info.height}，帧数=${info.frames.size}，总延迟=${info.frames.sumOf { it.delay_cs }}cs，循环=${info.repeat}，透明=${info.frames.any { it.transparent }}")
                            if (info.frames.size > 1) "GIF 动图保存成功" else "已原样保存单帧 GIF"
                        } else {
                            record_stage("保存原图")
                            val folder = ConfigV1.getFreedomDir(context).child("emoji").need()
                            val original = DownloadIntegrity.save(source.inputStream(), File(folder, "${System.currentTimeMillis()}.bin"),
                                source.length()) { checkpoint() }
                            KMediaUtils.notifyMediaUpdate(context, original.absolutePath)
                            val handler = if (kind == FileKind.HEIC) null else IsoBmffProbe.handlerType(source)
                            EmojiMediaSelection.hint(kind, handler, preference) ?: "保存成功!"
                        }
                        hook.showToast(context, result)
                        if (ConfigV1.get().vibrate) hook.vibrate(context, 5L)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        KLogCat.tagI(TAG, "表情保存失败；阶段=$stage，异常=${error.javaClass.simpleName}")
                        val message = when (stage) {
                            "验证源媒体", "解码或编码动画", "验证原生 GIF" -> "动图保存失败：无法完整提取或验证动画"
                            "发布相册" -> "GIF 相册写入失败，未留下半成品"
                            "下载" -> "表情下载失败或文件过大"
                            else -> "表情保存失败"
                        }
                        hook.showToast(context, message)
                    } finally {
                        work.deleteRecursively()
                    }
                }
            }.invokeOnCompletion { waiting.remove(url) }
        } catch (_: Exception) {
            waiting.remove(url)
            hook.showToast(context, "表情保存任务启动失败")
        }
    }

    internal fun encode(source: File, plan: HeifEmojiTimeline.Plan, work: File, checkpoint: () -> Unit): File {
        val gif = File(work, "encoded.gif")
        if (!gif.createNewFile()) throw IOException("表情 GIF 输出重名")
        var complete = false
        try {
            LimitedOutput(gif.outputStream().buffered()).use { output ->
                val writer = EmojiGifEncoder(output, plan.primary.width, plan.primary.height, plan.repeat, plan.alpha != null)
                HeifEmojiDecoder.stream(source, plan, work, checkpoint) { pixels, index ->
                    checkpoint()
                    writer.addFrame(pixels, plan.delays_cs[index])
                    checkpoint()
                }
                writer.finish()
            }
            complete = true
            return gif
        } finally {
            if (!complete) gif.delete()
        }
    }

    private fun verify_plan(info: EmojiGifCheck.Gif, plan: HeifEmojiTimeline.Plan) {
        if (info.width != plan.primary.width || info.height != plan.primary.height || info.frames.size <= 1 ||
            info.frames.size != plan.delays_cs.size || info.repeat != plan.repeat || info.frames.withIndex().any { (i, frame) ->
                !frame.full_canvas || frame.delay_cs != plan.delays_cs[i] || frame.transparent != (plan.alpha != null) ||
                    (plan.alpha != null && frame.disposal != 2)
            }
        ) throw IOException("生成 GIF 的帧、画布或循环与原动画不符")
    }

    private suspend fun publish_gif(context: Context, file: File, name: String, check: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 29) {
            publish_pending(context, file, name, check)
            return
        }
        val dir = ConfigV1.getFreedomDir(context).child("emoji").need()
        val written = DownloadIntegrity.save(file.inputStream(), File(dir, name), file.length()) { check() }
        var indexed = false
        try {
            indexed = withTimeoutOrNull(10_000) {
                suspendCancellableCoroutine<Boolean> { continuation ->
                    MediaScannerConnection.scanFile(context, arrayOf(written.absolutePath), arrayOf("image/gif")) { _, uri ->
                        if (continuation.isActive) continuation.resume(uri != null)
                    }
                }
            } == true
            if (!indexed) throw IOException("相册未收录 GIF")
        } finally {
            if (!indexed) written.delete()
        }
    }

    @RequiresApi(29)
    private fun publish_pending(context: Context, file: File, name: String, check: () -> Unit) {
        val resolver = context.contentResolver
        val media = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val fields = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/gif")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Freedom/emoji/")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val row = resolver.insert(media, fields) ?: throw IOException("无法创建 GIF 相册条目")
        var published = false
        try {
            val fd = resolver.openFileDescriptor(row, "w") ?: throw IOException("无法写入 GIF")
            ParcelFileDescriptor.AutoCloseOutputStream(fd).use { output ->
                file.inputStream().use { input -> DownloadIntegrity.copyValidated(input, output, byteArrayOf(), file.length()) { check() } }
                output.fd.sync()
            }
            if (resolver.openFileDescriptor(row, "r")?.use { it.statSize } != file.length()) {
                throw IOException("相册中的 GIF 长度不一致")
            }
            check()
            if (resolver.update(row, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) != 1) {
                throw IOException("GIF 相册发布未完成")
            }
            published = true
        } finally {
            if (!published) runCatching { resolver.delete(row, null, null) }
        }
    }

    private class LimitedOutput(output: OutputStream) : FilterOutputStream(output) {
        private var written = 0L
        override fun write(b: Int) { reserve(1); out.write(b) }
        override fun write(bytes: ByteArray, offset: Int, length: Int) { reserve(length); out.write(bytes, offset, length) }
        private fun reserve(length: Int) {
            written += length
            if (written > HeifEmojiTimeline.MAX_GIF_BYTES) throw IOException("GIF 输出超过处理上限")
        }
    }
}
