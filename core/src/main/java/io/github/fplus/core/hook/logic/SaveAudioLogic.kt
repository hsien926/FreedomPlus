// Kotlin · SaveAudioLogic.kt · Android 7+ / Legacy Xposed · 语音保存
package io.github.fplus.core.hook.logic

import android.content.Context
import com.freegang.extension.child
import com.freegang.extension.need
import com.freegang.ktutils.media.KMediaUtils
import com.freegang.ktutils.net.KHttpUtils
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.fplus.core.helper.VoiceSaveFiles
import io.github.xpler.core.XplerLog
import kotlinx.coroutines.CancellationException

class SaveAudioLogic(
    private val hook: BaseHook,
    private val context: Context,
    private val url: String,
    private val filename: String,
) {
    companion object {
        private val config get() = ConfigV1.get()
    }

    init {
        hook.singleLaunchIO("SaveAudio") {
            try {
                val parentPath = ConfigV1.getFreedomDir(context).child("audio").need()
                hook.showToast(context, "保存语音, 请稍后..")
                val resultFile = VoiceSaveFiles.save(parentPath, filename) { stage ->
                    KHttpUtils.download(sourceUrl = url, file = stage)
                }
                hook.showToast(context, "保存成功!")
                KMediaUtils.notifyMediaUpdate(context, resultFile.absolutePath)
                if (config.vibrate) hook.vibrate(context, 5L)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                XplerLog.e(error)
                hook.showToast(context, "保存失败!")
            }
        }
    }
}
