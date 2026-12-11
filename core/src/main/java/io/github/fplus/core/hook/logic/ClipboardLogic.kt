// Kotlin · ClipboardLogic.kt · Android 7+ / Xposed · 分享链接下载的全局剪贴板触发
package io.github.fplus.core.hook.logic

import android.app.Activity
import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.freegang.ktutils.app.KActivityUtils
import com.freegang.ktutils.app.KToastUtils
import com.freegang.ktutils.log.KLogCat
import io.github.fplus.core.base.BaseHook
import io.github.fplus.core.config.ConfigV1
import io.github.xpler.core.XplerLog
import io.github.xpler.core.entity.NoneHook
import java.lang.ref.WeakReference

/**
 * 分享链接下载的剪贴板触发。
 *
 * 原实现由 MainActivity / DetailActivity / 横屏页各自在 onResume 注册、onPause 注销：
 * 分享面板一旦把宿主 Activity 压到后台（图文作品的分享面板是独立页面），监听就被注销，
 * 复制链接后毫无反应；没有单独挂 Hook 的页面（搜索等）也永远不会触发。
 *
 * 这里改成进程内单例监听：只注册一次，仅抖音前台时响应，页面身份不再影响触发。
 */
object ClipboardLogic {
    private var listener: ClipboardManager.OnPrimaryClipChangedListener? = null

    /** 当前前台 Activity（由系统生命周期回调维护，不依赖具体页面类名） */
    @Volatile
    private var resumed_activity: WeakReference<Activity>? = null

    private val main_handler = Handler(Looper.getMainLooper())

    /** DownloadLogic 需要 hook 实例做 Toast / 弹窗 / 协程；NoneHook 不注册任何 Hook。 */
    private val hook by lazy {
        object : BaseHook() {
            override fun setTargetClass(): Class<*> = NoneHook::class.java
        }
    }

    fun register(app: Application) {
        if (listener != null) return

        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                resumed_activity = WeakReference(activity)
            }

            override fun onActivityPaused(activity: Activity) {
                if (resumed_activity?.get() === activity) resumed_activity = null
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })

        // 模块可能在首个 Activity 已 resume 之后才初始化（Android 17 异步启动），
        // 补一次当前前台 Activity，避免第一次分享要等切后台/回前台才生效。
        resumed_activity = KActivityUtils.getActiveActivity()?.let { WeakReference(it) }

        val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val new_listener = ClipboardManager.OnPrimaryClipChangedListener {
            // 剪贴板回调的线程由系统实现决定，Toast / 弹窗都必须在主线程，这里统一转主线程
            main_handler.post {
                runCatching { onClipChanged(manager) }.onFailure { XplerLog.e(it) }
            }
        }
        manager.addPrimaryClipChangedListener(new_listener)
        listener = new_listener
        KLogCat.tagI("Freedom+Clipboard", "全局剪贴板监听已注册")
    }

    private fun onClipChanged(manager: ClipboardManager) {
        val config = ConfigV1.get()
        if (!config.isDownload || !config.copyLinkDownload) return

        // 抖音不在前台时不响应：后台复制其它应用的链接不应弹窗
        val activity = resumed_activity?.get()?.takeIf { !it.isFinishing && !it.isDestroyed } ?: return
        if (!manager.hasPrimaryClip()) return

        val shareText = "${manager.primaryClip?.getItemAt(0)?.text}"
        if (!shareText.contains("http")) return

        // 跳过直播链接, 按文本检查
        if (shareText.contains("【抖音】") && shareText.contains("正在直播") && shareText.contains("一起支持")) {
            KToastUtils.show(activity, "不支持直播!")
            return
        }

        runCatching {
            val aweme = DownloadLogic.resolveCurrentAweme(activity)
            if (aweme == null) {
                KToastUtils.show(activity, "未获取到当前作品信息")
                return@runCatching
            }
            DownloadLogic(hook, activity, aweme)
        }.onFailure { XplerLog.e(it) }
    }
}
