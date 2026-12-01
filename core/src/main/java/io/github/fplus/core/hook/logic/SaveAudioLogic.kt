// Kotlin · SaveAudioLogic.kt · Android 7+ / Xposed · 语音保存（Download/Freedom/audio）
package io.github.fplus.core.hook.logic

import android.content.Context
import com.freegang.extension.child
import com.freegang.extension.need
import com.freegang.ktutils.media.KMediaUtils
import com.freegang.ktutils.net.KHttpUtils
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import java.io.File

class SaveAudioLogic(
    private val hook: BaseHook,
    private val context: Context,
    private val url: String,
    private val filename: String,
) {
    companion object {
        private val config get() = ConfigV1.get()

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

    private fun start_download() {
        hook.singleLaunchIO("SaveAudio") {
            try {
                // 默认保存路径: `/外置存储器/Download/Freedom/audio`
                val parentPath = ConfigV1.getFreedomDir(context).child("audio").need()

                // 扩展名跟随直链（评论语音实际是 AAC/m4a/mp4 容器，写死 mp3 会导致部分播放器识别异常）
                val ext = Regex("\\.(mp3|m4a|mp4|aac)(\\?|$)").find(url)?.groupValues?.get(1) ?: "m4a"

                // 构建保存文件名
                hook.showToast(context, "保存语音, 请稍后..")
                val resultFile = KHttpUtils.download(
                    sourceUrl = url,
                    file = File(parentPath, "${filename}.${ext}"),
                )
                if (resultFile != null) {
                    hook.showToast(context, "保存成功!")
                    KMediaUtils.notifyMediaUpdate(context, resultFile.absolutePath)
                    if (config.vibrate) hook.vibrate(context, 5L)
                } else {
                    hook.showToast(context, "保存失败!")
                }
            } finally {
                // 无论成功失败都解除占用，失败后可再次点击重试
                downloading.remove(url)
            }
        }
    }
}
