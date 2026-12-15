// Kotlin · HCommentAudio.kt · Android 7+ / Legacy Xposed · 精确身份绑定的评论语音长按保存
package io.github.fplus.core.hook

import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.fplus.core.helper.AudioUrlCache
import io.github.fplus.core.helper.VoiceMediaIdentity
import io.github.fplus.core.helper.VoiceMediaSource
import io.github.fplus.core.helper.VoiceSaveFiles
import io.github.fplus.core.hook.logic.SaveAudioLogic
import io.github.xpler.core.XplerLog
import io.github.xpler.core.entity.EmptyHook
import io.github.xpler.core.entity.NoneHook
import org.json.JSONObject
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 长按语音气泡后抬手保存。只接受绑定参数中的 CommentAudioStruct 与其自带 VOD JSON；
 * 不采集其它播放器，不按点播时序、当前播放文件、缓存修改时间或祖先对象图推断归属。
 * 旧版本缺少这些证据时提示不可下载，评论图片和原有播放不受影响。
 */
class HCommentAudio : BaseHook() {
    companion object {
        private const val AUDIO_VIEW = "com.ss.android.ugc.aweme.comment.audiocomment.ui.CommentCellAudioView"
        private const val AUDIO_STRUCT = "com.ss.android.ugc.aweme.comment.model.CommentAudioStruct"
        private val installed = AtomicBoolean(false)
        private val lock = Any()
        // HookEntity 在父类构造期调用 onInit；安装链路不读取尚未初始化的子类实例字段。
        private val bindings = WeakHashMap<View, Binding>()
        private val presses = WeakHashMap<View, Press>()
    }

    private class Binding(val vid: String?, val source: VoiceMediaSource?)
    private class Press(val binding: Binding, val started: Long, val x: Float, val y: Float)

    override fun setTargetClass(): Class<*> = if (enabled()) EmptyHook::class.java else NoneHook::class.java

    override fun onInit() {
        if (!enabled() || !installed.compareAndSet(false, true)) return
        val hooks = mutableListOf<XC_MethodHook.Unhook>()
        try {
            val audio_class = Class.forName(AUDIO_VIEW, false, param.classLoader)
            if (!View::class.java.isAssignableFrom(audio_class)) throw IllegalStateException("语音气泡类型不支持")
            val bind_methods = binding_methods(audio_class)
            if (bind_methods.isEmpty()) throw NoSuchMethodException("语音绑定签名未匹配")
            for (method in bind_methods) {
                runCatching {
                    method.isAccessible = true
                    hooks += XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val view = param.thisObject as? View ?: return
                            if (!audio_class.isInstance(view)) return
                            synchronized(lock) {
                                bindings.remove(view)
                                presses.remove(view)
                            }
                        }

                        override fun afterHookedMethod(param: MethodHookParam) {
                            val view = param.thisObject as? View ?: return
                            if (!audio_class.isInstance(view) || param.hasThrowable() || !enabled()) return
                            runCatching {
                                val audio = param.args.firstOrNull { it?.javaClass?.name == AUDIO_STRUCT }
                                val vid = audio?.let(VoiceMediaIdentity::read_struct_vid)
                                val source = if (vid != null) read_vod_source(vid, audio) else null
                                if (source != null) AudioUrlCache.put(source)
                                synchronized(lock) { bindings[view] = Binding(vid, source) }
                            }.onFailure { XplerLog.e(it) }
                        }
                    })
                }.onFailure { XplerLog.e(it) }
            }
            if (hooks.isEmpty()) throw IllegalStateException("语音绑定 hook 未安装")

            // 41.3.0 覆写此方法；继承实现时仍只处理精确目标类型，不替换宿主监听器。
            val dispatch = audio_class.getMethod("dispatchTouchEvent", MotionEvent::class.java)
            hooks += XposedBridge.hookMethod(dispatch, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    if (!audio_class.isInstance(view)) return
                    val event = param.args.firstOrNull() as? MotionEvent ?: return
                    runCatching {
                        if (handle_touch(view, event)) param.result = true
                    }.onFailure { XplerLog.e(it) }
                }
            })
            XplerLog.i("[HCommentAudio] 已安装精确语音绑定与长按入口, bind=${hooks.size - 1}")
        } catch (error: Throwable) {
            hooks.forEach { runCatching { it.unhook() } }
            installed.set(false)
            XplerLog.i("[HCommentAudio] 语音入口跳过: ${error.javaClass.simpleName}")
        }
    }

    private fun enabled(): Boolean = runCatching { ConfigV1.get().isEmojiDownload }.getOrDefault(false)

    private fun binding_methods(audio_class: Class<*>): List<Method> {
        val methods = mutableListOf<Method>()
        var type: Class<*>? = audio_class
        while (type != null && type != View::class.java && type != Any::class.java) {
            methods += type.declaredMethods.filter {
                !Modifier.isStatic(it.modifiers) && !Modifier.isAbstract(it.modifiers) &&
                    it.parameterTypes.count { argument -> argument.name == AUDIO_STRUCT } == 1
            }
            type = type.superclass
        }
        return methods.distinct()
    }

    private fun read_vod_source(vid: String, audio: Any): VoiceMediaSource? {
        for (json in VoiceMediaIdentity.vod_json_candidates(audio)) {
            val source = runCatching {
                val vod = JSONObject(json)
                val vod_vid = vod.opt("video_id") as? String ?: return@runCatching null
                if (vod_vid != vid) return@runCatching null
                val videos = vod.optJSONArray("video_list") ?: return@runCatching null
                for (index in 0 until minOf(videos.length(), 32)) {
                    val video = videos.optJSONObject(index) ?: continue
                    val entry_vid = video.opt("video_id")
                    if (entry_vid != null && entry_vid != JSONObject.NULL && entry_vid != vid) continue
                    VoiceMediaSource.from_vod(
                        vid, vod_vid, video.opt("main_url") as? String, video.opt("backup_url") as? String,
                    )?.let { return@runCatching it }
                }
                null
            }.getOrNull()
            if (source != null) return source
        }
        return null
    }

    private fun handle_touch(view: View, event: MotionEvent): Boolean {
        if (!enabled()) {
            synchronized(lock) { presses.remove(view) }
            return false
        }
        val slop = ViewConfiguration.get(view.context).scaledTouchSlop.toFloat()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> synchronized(lock) {
                presses.remove(view)
                val binding = bindings[view] ?: return@synchronized
                if (event.pointerCount == 1) presses[view] = Press(binding, event.eventTime, event.rawX, event.rawY)
            }
            MotionEvent.ACTION_MOVE -> synchronized(lock) {
                val press = presses[view] ?: return@synchronized
                if (event.pointerCount != 1 || moved(press, event, slop)) presses.remove(view)
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> synchronized(lock) { presses.remove(view) }
            MotionEvent.ACTION_UP -> {
                val press = synchronized(lock) {
                    val pending = presses.remove(view)
                    pending?.takeIf { it.binding === bindings[view] }
                } ?: return false
                if (event.pointerCount != 1 || moved(press, event, slop) ||
                    event.eventTime - press.started < ViewConfiguration.getLongPressTimeout()) return false
                val vid = press.binding.vid
                val source = press.binding.source ?: vid?.let(AudioUrlCache::get)
                if (vid == null || source == null || source.vid != vid) {
                    showToast(view.context, "该语音缺少可确认的下载地址, 暂不可下载")
                    return false
                }
                SaveAudioLogic(this, view.context, source.url, VoiceSaveFiles.unique_name(vid))
                return true
            }
        }
        return false
    }

    private fun moved(press: Press, event: MotionEvent, slop: Float): Boolean =
        kotlin.math.abs(event.rawX - press.x) > slop || kotlin.math.abs(event.rawY - press.y) > slop
}
