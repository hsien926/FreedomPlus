// Kotlin · SaveAudioLogic.kt · Android 7+ / Xposed · 语音保存（Download/Freedom/audio）
package io.github.fplus.core.hook.logic

import android.content.Context
import com.freegang.extension.child
import com.freegang.extension.need
import com.freegang.ktutils.media.KMediaUtils
import com.freegang.ktutils.net.KHttpUtils
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.xpler.core.XplerLog
import java.io.File

class SaveAudioLogic(
    private val hook: BaseHook,
    private val context: Context,
    private val url: String,
    private val filename: String,
    // 本地缓存直取源（宿主 TTNet 缓存的 .mdl 即完整音频容器）；非空时不走网络
    private val sourceFile: File? = null,
) {
    companion object {
        private val config get() = ConfigV1.get()

        /** 单次下载失败后的最大重试次数（不含首次） */
        private const val MAX_RETRY = 2

        // 进行中的下载任务（按源地址去重）：同一地址重复触发直接提示，结束（成功/失败）后移除，允许重试
        private val downloading: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

        // 对外查询：当前地址是否正在下载（供调用方做双保险）
        fun isDownloading(url: String): Boolean = downloading.contains(url)
    }

    init {
        // 重复点击保护：同一条语音正在保存时不再起新任务
        if (downloading.add(url)) {
            start_download()
        } else {
            hook.showToast(context, "语音保存中, 请稍后..")
        }
    }

    /** 按文件头嗅探音频容器格式 */
    private fun detect_ext(file: File): String = runCatching {
        file.inputStream().use { ins ->
            val head = ByteArray(16)
            val n = ins.read(head)
            val text = String(head, 0, maxOf(n, 0), Charsets.ISO_8859_1)
            when {
                text.contains("ftyp") -> "m4a"
                text.startsWith("ID3") || (head[0].toInt() == 0xFF && (head[1].toInt() and 0xE0) == 0xE0) -> "mp3"
                else -> "m4a"
            }
        }
    }.getOrDefault("m4a")

    private fun start_download() {
        // 使用独立 IO 任务：不同语音可并行保存；同一地址的重复触发已由 downloading 拦截
        hook.launchIO {
            try {
                // 默认保存路径: `/外置存储器/Download/Freedom/audio`，与视频/图片/音乐保持同一套目录逻辑
                val parentPath = ConfigV1.getFreedomDir(context).child("audio").need()

                hook.showToast(context, "保存语音, 请稍后..")

                var resultFile: File? = null
                var lastError: Throwable? = null
                var failedTarget: File? = null

                val source = sourceFile
                if (source != null) {
                    // 本地缓存直取：宿主缓存文件（.mdl）即完整音频容器，
                    // 按文件头嗅探扩展名后直接复制，不经过网络
                    val ext = detect_ext(source)
                    val target = File(parentPath, "${filename}.${ext}")
                    runCatching {
                        // 与 KHttpUtils.download 行为一致：不覆盖已有目标，同名冲突视为失败
                        source.copyTo(target, overwrite = false)
                    }.onSuccess {
                        resultFile = target
                    }.onFailure {
                        lastError = it
                        XplerLog.e(it)
                    }
                    if (resultFile == null) failedTarget = target
                } else {
                    // 扩展名跟随直链（评论语音实际是 AAC/m4a/mp4 容器，写死 mp3 会导致部分播放器识别异常）
                    val ext = Regex("\\.(mp3|m4a|mp4|aac)(\\?|$)").find(url)?.groupValues?.get(1) ?: "m4a"
                    val target = File(parentPath, "${filename}.${ext}")

                    // 失败重试：网络抖动/短链偶发失败时按退避间隔重试；KHttpUtils 内部会清理不完整文件
                    for (attempt in 0..MAX_RETRY) {
                        runCatching {
                            KHttpUtils.download(sourceUrl = url, file = target)
                        }.onSuccess {
                            resultFile = it
                        }.onFailure {
                            lastError = it
                            XplerLog.e(it)
                        }
                        if (resultFile != null) break
                        if (attempt < MAX_RETRY) {
                            // 1s / 2s 退避，给网络恢复留出时间
                            Thread.sleep(1000L * (attempt + 1))
                        }
                    }
                    if (resultFile == null) failedTarget = target
                }

                if (resultFile != null) {
                    hook.showToast(context, "保存成功!")
                    KMediaUtils.notifyMediaUpdate(context, resultFile!!.absolutePath)
                    if (config.vibrate) hook.vibrate(context, 5L)
                } else {
                    // 双保险：失败后清理可能残留的不完整文件，避免占用本地空间
                    runCatching { failedTarget?.takeIf { it.exists() }?.delete() }
                    XplerLog.e("[SaveAudioLogic] 语音保存失败, last=${lastError?.message}")
                    if (source != null) {
                        // 缓存直取失败与网络无关，提示语不误导用户排查网络
                        hook.showToast(context, "保存语音失败: ${lastError?.message ?: "未知错误"}")
                    } else {
                        hook.showToast(context, "保存失败, 请检查网络后重试")
                    }
                }

            } catch (e: Exception) {
                XplerLog.e(e)
                hook.showToast(context, "保存语音失败: ${e.message ?: "未知错误"}")
            } finally {
                // 无论成功失败都解除占用，失败后可再次点击重试
                downloading.remove(url)
            }
        }
    }
}
