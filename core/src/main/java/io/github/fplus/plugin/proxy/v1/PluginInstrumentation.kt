package io.github.fplus.plugin.proxy.v1

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PersistableBundle
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import com.freegang.extension.classLoader
import io.github.fplus.plugin.base.IPluginActivity
import io.github.fplus.plugin.injectRes
import io.github.xpler.core.XplerLog
import io.github.xpler.loader.moduleClassloader
import java.lang.reflect.Method

@Keep
class PluginInstrumentation(
    private val mBase: Instrumentation,
    private val stubActivity: String,
) : Instrumentation() {
    companion object {
        const val PLUGIN_PROXY_ACTIVITY = "xpler_plugin"

        /** pending 兜底的有效窗口：改写后超过该时长未消费即视为过期，避免残留记录劫持宿主页面 */
        private const val PENDING_TIMEOUT_MS = 10_000L

        /**
         * 最近一次「已改写为 stub」的模块 Activity 类名与记录时刻。
         *
         * 兜底用途：改写发生在 execStartActivity，而真正的实例化在 newActivity。
         * 两者之间 Intent 可能被宿主/AMS 重新构造而丢掉自定义 extra（此时用户会看到
         * stub 对应的宿主页面，例如「抖音的关于页」）。这里保留一次记录，
         * newActivity 拿不到 extra 时按它兜底，保证设置页不会退化成 stub。
         *
         * 约束：stub 复用宿主真实页面（关于页），仅凭 className 无法区分
         * 「被改写的模块页」与「宿主真的打开该页」，因此兜底必须满足
         * 目标类 == stub、一次性消费、有效期限制三个条件，否则残留记录会把
         * 宿主任意页面（甚至真的关于页）劫持成模块页。
         */
        @Volatile
        private var pending_plugin_activity: String? = null

        @Volatile
        private var pending_plugin_at: Long = 0L

        /** execStartActivity 改写成功时记录，带时间戳供兜底判断有效期 */
        private fun markPending(name: String) {
            pending_plugin_activity = name
            pending_plugin_at = android.os.SystemClock.elapsedRealtime()
        }

        /** 按类名实例化模块 Activity（模块 ClassLoader 优先） */
        private fun loadPluginActivity(pluginName: String): Activity? {
            return runCatching {
                val loader = moduleClassloader ?: PluginInstrumentation::class.java.classLoader
                loader.loadClass(pluginName).newInstance() as Activity
            }.onFailure {
                XplerLog.e("plugin: 实例化 $pluginName 失败：${it.javaClass.name}: ${it.message}")
            }.getOrNull()
        }

        /**
         * 从 Intent 中解析并实例化模块 Activity。
         *
         * 优先用 extra；拿不到时仅当目标类就是 stub 且 pending 仍在有效期内才兜底
         * （Intent 可能被宿主/AMS 重建而丢掉自定义 extra）。宿主自己的页面
         * className 与 stub 不同，绝不触发兜底。
         */
        internal fun resolvePluginActivity(intent: Intent?, className: String?, stubActivity: String): Activity? {
            val fromExtra = intent?.getStringExtra(PLUGIN_PROXY_ACTIVITY).orEmpty()
            if (fromExtra.isNotEmpty()) {
                // extra 命中即本次模块页实例化完成，pending 用完即弃
                pending_plugin_activity = null
                return loadPluginActivity(fromExtra)
            }
            if (className != stubActivity) return null
            val pending = pending_plugin_activity ?: return null
            val elapsed = android.os.SystemClock.elapsedRealtime() - pending_plugin_at
            pending_plugin_activity = null
            if (pending_plugin_at <= 0L || elapsed > PENDING_TIMEOUT_MS) {
                XplerLog.d("plugin: pending 已过期(${elapsed}ms)，按 stub 原样创建")
                return null
            }
            XplerLog.e("plugin: newActivity 缺少代理标记，已按 pending 兜底 -> $pending")
            return loadPluginActivity(pending)
        }
    }

    override fun newApplication(cl: ClassLoader?, className: String?, context: Context?): Application {
        return mBase.newApplication(cl, className, context)
    }

    override fun callApplicationOnCreate(app: Application?) {
        mBase.callApplicationOnCreate(app)
    }

    override fun callActivityOnCreate(activity: Activity?, icicle: Bundle?) {
        injectResForPluginActivity(activity)
        mBase.callActivityOnCreate(activity, icicle)
    }

    override fun callActivityOnCreate(activity: Activity?, icicle: Bundle?, persistentState: PersistableBundle?) {
        injectResForPluginActivity(activity)
        mBase.callActivityOnCreate(activity, icicle, persistentState)
    }

    /**
     * 只给模块自己的代理 Activity 注入模块资源。
     *
     * 以前对宿主每个 Activity 都 addAssetPath，31.7.2 + Android 15 上会让 Theme 解析失败：
     * `VisualSearchActivity` 启动时 `setContentView` 抛
     * `IllegalStateException: You need to use a Theme.AppCompat theme`
     * （外层包装成 `themeId:0xnull`）。模块 UI 用资源前都会自己 injectRes，
     * 这里没必要碰宿主 Activity。
     */
    private fun injectResForPluginActivity(activity: Activity?) {
        if (activity == null) return
        if (activity.javaClass.name != stubActivity) return
        injectRes(activity.resources)
    }

    override fun callActivityOnDestroy(activity: Activity?) {
        mBase.callActivityOnDestroy(activity)
    }

    override fun callActivityOnRestoreInstanceState(activity: Activity, savedInstanceState: Bundle) {
        mBase.callActivityOnRestoreInstanceState(activity, savedInstanceState)
    }

    override fun callActivityOnRestoreInstanceState(
        activity: Activity,
        savedInstanceState: Bundle?,
        persistentState: PersistableBundle?
    ) {
        mBase.callActivityOnRestoreInstanceState(activity, savedInstanceState, persistentState)
    }

    override fun callActivityOnPostCreate(activity: Activity, savedInstanceState: Bundle?) {
        mBase.callActivityOnPostCreate(activity, savedInstanceState)
    }

    override fun callActivityOnPostCreate(
        activity: Activity,
        savedInstanceState: Bundle?,
        persistentState: PersistableBundle?
    ) {
        mBase.callActivityOnPostCreate(activity, savedInstanceState, persistentState)
    }

    override fun callActivityOnNewIntent(activity: Activity?, intent: Intent?) {
        mBase.callActivityOnNewIntent(activity, intent)
    }

    override fun callActivityOnStart(activity: Activity?) {
        mBase.callActivityOnStart(activity)
    }

    override fun callActivityOnRestart(activity: Activity?) {
        mBase.callActivityOnRestart(activity)
    }

    override fun callActivityOnResume(activity: Activity?) {
        mBase.callActivityOnResume(activity)
    }

    override fun callActivityOnStop(activity: Activity?) {
        mBase.callActivityOnStop(activity)
    }

    override fun callActivityOnSaveInstanceState(activity: Activity, outState: Bundle) {
        mBase.callActivityOnSaveInstanceState(activity, outState)
    }

    override fun callActivityOnSaveInstanceState(
        activity: Activity,
        outState: Bundle,
        outPersistentState: PersistableBundle
    ) {
        mBase.callActivityOnSaveInstanceState(activity, outState, outPersistentState)
    }

    override fun callActivityOnPause(activity: Activity?) {
        mBase.callActivityOnPause(activity)
    }

    override fun callActivityOnUserLeaving(activity: Activity?) {
        mBase.callActivityOnUserLeaving(activity)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun callActivityOnPictureInPictureRequested(activity: Activity) {
        mBase.callActivityOnPictureInPictureRequested(activity)
    }

    @Keep
    @SuppressLint("DiscouragedPrivateApi")
    fun execStartActivity(
        who: Context?,
        contextThread: IBinder?,
        token: IBinder?,
        target: Activity?,
        intent: Intent?,
        requestCode: Int,
        options: Bundle?
    ): ActivityResult? {
        try {
            var newIntent = intent
            if (intent?.component != null) {
                val target = intent.component?.className.orEmpty()
                try {
                    val loader = moduleClassloader ?: PluginInstrumentation::class.java.classLoader
                    val pluginClazz = runCatching { loader.loadClass(target) }.getOrNull()
                    if (pluginClazz != null && IPluginActivity::class.java.isAssignableFrom(pluginClazz)) {
                        newIntent = Intent().apply { setClassName(who!!, stubActivity) }
                        intent.extras?.let { newIntent.putExtras(it) }
                        newIntent.putExtra(PLUGIN_PROXY_ACTIVITY, pluginClazz.name)
                        // 兜底：newActivity 若拿不到 extra（Intent 被宿主/AMS 重建），仍能还原模块页
                        markPending(pluginClazz.name)
                        XplerLog.d("plugin: $target -> stub($stubActivity)")
                    }
                } catch (e: Exception) {
                    XplerLog.e("plugin: 解析 $target 失败 ${e.javaClass.name}: ${e.message}")
                }
            }

            // 分发宿主 Activity 启动事件（稳定时机锚点）：用原始 intent 的目标页分发，
            // newIntent 可能已被改写为 stub
            io.github.fplus.plugin.proxy.v1.PluginBridge.dispatchActivityLaunched(intent?.component?.className)

            val execStartActivity: Method = Instrumentation::class.java.getDeclaredMethod(
                "execStartActivity",
                Context::class.java,
                IBinder::class.java,
                IBinder::class.java,
                Activity::class.java,
                Intent::class.java,
                Int::class.javaPrimitiveType,
                Bundle::class.java
            )

            return execStartActivity.invoke(
                mBase,
                who,
                contextThread,
                token,
                target,
                newIntent,
                requestCode,
                options,
            ) as ActivityResult?
        } catch (e: Exception) {
            throw e
        }
    }

    override fun newActivity(cl: ClassLoader?, className: String?, intent: Intent?): Activity {
        val plugin = resolvePluginActivity(intent, className, stubActivity)
        plugin?.let { return it }
        return mBase.newActivity(cl, className, intent)
    }

}
