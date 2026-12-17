// Kotlin · CommentEmojiGifSave.kt · Android API 24+ · 评论表情原生保存/HEIF 转 GIF
package io.github.fplus.core.hook.logic

import android.content.ContentValues
import android.content.ContentUris
import android.content.Context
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal object CommentEmojiGifSave {
    private const val TAG = "CommentEmojiGifSave"
    private const val MAX_WAITING = 4
    private val tasks = EmojiSaveTasks(MAX_WAITING)
    private val heif_encoding_slot = Semaphore(1)
    private val webp_encoding_slot = Semaphore(1)

    fun start(hook: BaseHook, context: Context, url: String, preference: EmojiAnimateFormat) {
        start(hook, context, listOf(url), preference)
    }

    fun start(hook: BaseHook, context: Context, urls: List<String>, preference: EmojiAnimateFormat) {
        val candidates = urls.filter { it.isNotBlank() }.distinct()
        if (candidates.isEmpty()) {
            hook.showToast(context, "未找到表情源")
            return
        }
        when (tasks.admit(candidates)) {
            EmojiSaveTasks.Admission.DUPLICATE -> {
                hook.showToast(context, if (tasks.stage(candidates) == EmojiSaveTasks.Stage.WAIT_ENCODE)
                    "该表情正在等待转码" else "该表情正在保存")
                return
            }
            EmojiSaveTasks.Admission.FULL -> {
                hook.showToast(context, "表情保存任务较多，请稍后重试")
                return
            }
            EmojiSaveTasks.Admission.ACCEPTED -> Unit
        }
        val app = context.applicationContext
        val token = UUID.randomUUID().toString()
        val started = System.nanoTime()
        hook.showToast(context, "正在保存表情…")
        try {
            hook.launchIO {
                val scope = currentCoroutineContext()
                val checkpoint: () -> Unit = { scope.ensureActive() }
                val work = File(app.cacheDir, "freedom-emoji-$token")
                var stage = EmojiSaveTasks.Stage.DOWNLOAD
                var stage_started = started
                var outcome = "failed"
                fun record_stage(value: EmojiSaveTasks.Stage) {
                    val now = System.nanoTime()
                    KLogCat.tagI(TAG, "任务=${token.take(8)}，阶段=$stage，耗时ms=${(now - stage_started) / 1_000_000}")
                    stage = value
                    stage_started = now
                    tasks.stage(candidates, value)
                }
                try {
                    if (!work.mkdir()) throw IOException("无法创建表情临时目录")
                    var fallback: Source? = null
                    var selected: Source? = null
                    val probe_budget = EmojiSaveProbeBudget()
                    for ((index, url) in candidates.withIndex()) {
                        checkpoint()
                        val timeout_ms = probe_budget.next_timeout_ms()
                        if (timeout_ms == 0L) {
                            KLogCat.tagI(TAG, "任务=${token.take(8)}，探测预算耗尽，已缓存原始候选=${fallback != null}")
                            break
                        }
                        try {
                            record_stage(EmojiSaveTasks.Stage.DOWNLOAD)
                            val source = KHttpUtils.downloadBounded(url, File(work, "source-$index.bin"),
                                HeifEmojiTimeline.MAX_INPUT_BYTES, timeout_ms, checkpoint)
                            checkpoint()
                            if (source.length() !in 1L..HeifEmojiTimeline.MAX_INPUT_BYTES) throw IOException("表情原文件超过处理上限")
                            record_stage(EmojiSaveTasks.Stage.INSPECT)
                            val kind = KFileUtils.getFileKind(source)
                            val heif = if (kind == FileKind.HEIC) HeifEmojiTimeline.inspect(source) else null
                            val webp = if (kind == FileKind.WEBP) WebpTimeline.inspect(source) else null
                            val gif = if (kind == FileKind.GIF) EmojiGifCheck.inspect(source, checkpoint) else null
                            val current = Source(source, kind, heif, webp, gif)
                            KLogCat.tagI(TAG, "任务=${token.take(8)}，候选=$index，类型=$kind，字节=${source.length()}，动画=${current.animated}")
                            if (current.animated) { selected = current; break }
                            if (fallback == null) fallback = current else source.delete()
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            KLogCat.tagI(TAG, "任务=${token.take(8)}，候选=$index，阶段=$stage，异常=${error.javaClass.simpleName}")
                        }
                    }
                    val chosen = selected ?: fallback ?: throw IOException("无可用表情源")
                    val output = if (chosen.heif != null || chosen.webp != null) {
                        record_stage(EmojiSaveTasks.Stage.WAIT_ENCODE)
                        hook.showToast(context, "正在准备表情转码…")
                        val encoding_slot = if (chosen.heif != null) heif_encoding_slot else webp_encoding_slot
                        encoding_slot.withPermit {
                            record_stage(EmojiSaveTasks.Stage.ENCODE)
                            hook.showToast(context, "正在转换表情动图…")
                            if (chosen.heif != null) encode(chosen.file, chosen.heif, work, checkpoint)
                            else WebpGifEncoder.encode(chosen.file, chosen.webp!!, File(work, "encoded.gif"), checkpoint)
                        }
                    } else chosen.file
                    record_stage(EmojiSaveTasks.Stage.VERIFY)
                    val output_kind = if (chosen.heif != null || chosen.webp != null) FileKind.GIF else chosen.kind
                    val info = if (output_kind == FileKind.GIF) chosen.gif ?: EmojiGifCheck.inspect(output, checkpoint) else null
                    if (chosen.heif != null) verify_plan(info!!, chosen.heif)
                    if (chosen.webp != null) verify_webp(info!!, chosen.webp)
                    if (info != null) KLogCat.tagI(TAG, "任务=${token.take(8)}，类型=GIF，尺寸=${info.width}x${info.height}，帧数=${info.frames.size}，总延迟cs=${info.frames.sumOf { it.delay_cs }}，循环=${info.repeat}")
                    record_stage(EmojiSaveTasks.Stage.PUBLISH)
                    val name = "Emoji_${System.currentTimeMillis()}_${token.take(8)}${output_kind?.suffix ?: ".bin"}"
                    publish_media(app, output, name, output_kind, checkpoint)
                    outcome = "success"
                    val result = when {
                        info != null && info.frames.size > 1 -> "GIF 动图保存成功"
                        info != null -> "已原样保存单帧 GIF（静态源）"
                        output_kind in setOf(FileKind.JPG, FileKind.PNG, FileKind.WEBP, FileKind.HEIC) ->
                            "已保存原始图片（静态源，${output_kind?.suffix}）"
                        else -> EmojiMediaSelection.hint(output_kind, IsoBmffProbe.handlerType(output), preference)
                            ?: "原始媒体保存成功"
                    }
                    hook.showToast(context, result)
                    if (ConfigV1.get().vibrate) runCatching { hook.vibrate(context, 5L) }
                } catch (cancelled: CancellationException) {
                    outcome = "cancelled"
                    throw cancelled
                } catch (error: Exception) {
                    KLogCat.tagI(TAG, "任务=${token.take(8)}，阶段=$stage，异常=${error.javaClass.simpleName}")
                    hook.showToast(context, when (stage) {
                        EmojiSaveTasks.Stage.WAIT_ENCODE, EmojiSaveTasks.Stage.ENCODE, EmojiSaveTasks.Stage.VERIFY -> "动图保存失败：无法完整提取或验证动画"
                        EmojiSaveTasks.Stage.PUBLISH -> "媒体写入失败，请重试"
                        else -> "表情下载或源验证失败，请重试"
                    })
                } finally {
                    val now = System.nanoTime()
                    KLogCat.tagI(TAG, "任务=${token.take(8)}，阶段=$stage，耗时ms=${(now - stage_started) / 1_000_000}，总耗时ms=${(now - started) / 1_000_000}，结果=$outcome")
                    work.deleteRecursively()
                }
            }.invokeOnCompletion { tasks.finish(candidates) }
        } catch (_: Exception) {
            tasks.finish(candidates)
            hook.showToast(context, "表情保存任务启动失败")
        }
    }

    private data class Source(val file: File, val kind: FileKind?, val heif: HeifEmojiTimeline.Plan?,
        val webp: WebpTimeline.Plan?, val gif: EmojiGifCheck.Gif?) {
        val animated: Boolean get() = heif != null || webp != null || (gif?.frames?.size ?: 0) > 1
    }

    internal fun encode(source: File, plan: HeifEmojiTimeline.Plan, work: File, checkpoint: () -> Unit): File {
        val gif = File(work, "encoded.gif")
        if (!gif.createNewFile()) throw IOException("表情 GIF 输出重名")
        var complete = false
        try {
            LimitedOutput(gif.outputStream().buffered()).use { output ->
                val writer = EmojiGifEncoder(output, plan.primary.width, plan.primary.height, plan.repeat, plan.alpha != null)
                var writer_ns = 0L
                var encoded_frames = 0
                var stream_complete = false
                val stream_started = System.nanoTime()
                try {
                    HeifEmojiDecoder.stream(source, plan, work, checkpoint) { pixels, index ->
                        checkpoint()
                        val frame_started = System.nanoTime()
                        try {
                            writer.addFrame(pixels, plan.delays_cs[index])
                            encoded_frames++
                        } finally {
                            writer_ns += System.nanoTime() - frame_started
                        }
                        checkpoint()
                    }
                    stream_complete = true
                } finally {
                    val stream_ns = System.nanoTime() - stream_started
                    KLogCat.tagI(TAG, "任务=${work.name.removePrefix("freedom-emoji-").take(8)}，HEIF流总耗时ms=${stream_ns / 1_000_000}，帧编码累计ms=${writer_ns / 1_000_000}，估算解码耗时ms=${(stream_ns - writer_ns).coerceAtLeast(0) / 1_000_000}，已编码帧数=$encoded_frames，预期帧数=${plan.delays_cs.size}，流完成=$stream_complete")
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

    private fun verify_webp(info: EmojiGifCheck.Gif, plan: WebpTimeline.Plan) {
        val delays = HeifEmojiTimeline.gif_delays(plan.durations_ms.map { it.coerceAtLeast(10) * 1000 }.toLongArray())
        if (info.width != plan.width || info.height != plan.height || info.frames.size != plan.frames.size ||
            info.frames.size < 2 || info.repeat != plan.repeat || info.frames.withIndex().any { (index, frame) ->
                !frame.full_canvas || frame.delay_cs != delays[index] || frame.transparent != plan.transparent ||
                    (plan.transparent && frame.disposal != 2)
            }) throw IOException("生成 GIF 与 WebP 动画不符")
    }

    private fun publish_media(context: Context, file: File, name: String, kind: FileKind?, check: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 29) {
            publish_pending(context, file, name, kind, check)
            return
        }
        publish_legacy(context, file, name, kind, check)
    }

    private fun mime_type(kind: FileKind?): String = when (kind) {
        FileKind.GIF -> "image/gif"
        FileKind.JPG -> "image/jpeg"
        FileKind.PNG -> "image/png"
        FileKind.WEBP -> "image/webp"
        FileKind.HEIC -> "image/heic"
        FileKind.MP4 -> "video/mp4"
        FileKind.M4A -> "audio/mp4"
        null -> "application/octet-stream"
    }

    @Suppress("DEPRECATION")
    private fun publish_legacy(context: Context, file: File, name: String, kind: FileKind?, check: () -> Unit) {
        val resolver = context.contentResolver
        val dir = ConfigV1.getFreedomDir(context).child("emoji").need()
        val written = DownloadIntegrity.save(file.inputStream(), File(dir, name), file.length()) { check() }
        var committed = false
        try {
            check()
            val media = when {
                mime_type(kind).startsWith("image/") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                kind == FileKind.MP4 -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                kind == FileKind.M4A -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                else -> MediaStore.Files.getContentUri("external")
            }
            // API 24–28 没有 IS_PENDING：完整文件落盘后才创建可见媒体行，不等待异步扫描。
            EmojiSavePublication.publish(
                create = { resolver.insert(media, ContentValues().apply {
                    put(MediaStore.MediaColumns.DATA, written.absolutePath)
                    put(MediaStore.MediaColumns.DISPLAY_NAME, written.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime_type(kind))
                    put(MediaStore.MediaColumns.SIZE, written.length())
                }) ?: throw IOException("无法创建媒体条目") },
                write = { row -> verify_index(context, row, file.length(), mime_type(kind)) },
                commit = { check() },
                rollback = { row -> cleanup_row(context, row) },
            )
            committed = true
        } finally {
            if (!committed && written.exists() && !written.delete()) KLogCat.tagI(TAG, "旧版媒体发布回滚文件清理失败")
        }
    }

    @RequiresApi(29)
    private fun publish_pending(context: Context, file: File, name: String, kind: FileKind?, check: () -> Unit) {
        val resolver = context.contentResolver
        val media = if (kind == FileKind.GIF) MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val mime = mime_type(kind)
        val fields = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${if (kind == FileKind.GIF) Environment.DIRECTORY_PICTURES else Environment.DIRECTORY_DOWNLOADS}/Freedom/emoji/")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        EmojiSavePublication.publish(
            create = { resolver.insert(media, fields) ?: throw IOException("无法创建媒体条目") },
            write = { row ->
                check()
                val fd = resolver.openFileDescriptor(row, "w") ?: throw IOException("无法写入媒体")
                ParcelFileDescriptor.AutoCloseOutputStream(fd).use { output ->
                    file.inputStream().use { input -> DownloadIntegrity.copyValidated(input, output, byteArrayOf(), file.length()) { check() } }
                    output.fd.sync()
                }
                if (resolver.openFileDescriptor(row, "r")?.use { it.statSize } != file.length())
                    throw IOException("媒体落盘长度不一致")
            },
            commit = { row ->
                check()
                if (resolver.update(row, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) != 1)
                    throw IOException("媒体发布未完成")
                verify_index(context, row, file.length(), mime)
                // Downloads 中图片必须同时进入 Images 索引，否则不报告相册保存成功。
                if (mime.startsWith("image/") && kind != FileKind.GIF) {
                    val image = ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), ContentUris.parseId(row))
                    verify_index(context, image, file.length(), mime)
                }
            },
            rollback = { row -> cleanup_row(context, row) },
        )
    }

    private fun verify_index(context: Context, row: android.net.Uri, expected: Long, mime: String) {
        val fields = arrayOf(MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.MIME_TYPE)
        context.contentResolver.query(row, fields, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && cursor.getLong(0) == expected && cursor.getString(1) == mime) return
        }
        throw IOException("媒体索引未确认完整文件")
    }

    private fun cleanup_row(context: Context, row: android.net.Uri) {
        val removed = runCatching { context.contentResolver.delete(row, null, null) }
        if (removed.getOrDefault(0) != 1) KLogCat.tagI(TAG, "媒体发布回滚条目清理失败")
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
