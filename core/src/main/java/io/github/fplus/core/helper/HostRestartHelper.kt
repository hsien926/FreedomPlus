// Kotlin · HostRestartHelper.kt · Android 7+ / Legacy Xposed · 真实进程重启与限时主页面准备
package io.github.fplus.core.helper

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import com.freegang.ktutils.app.KActivityUtils
import com.freegang.ktutils.app.KToastUtils
import io.github.xpler.core.XplerLog
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

object HostRestartHelper {
    fun restart(activity: Activity) {
        val method = HostRestartMethod.select(DexkitBuilder.restartUtilsClazz, Context::class.java)
        if (method == null) {
            KToastUtils.show(activity, "没有匹配到可靠的重启入口，请手动结束抖音后再打开")
            return
        }
        val app = activity.application
        val main_type = runCatching {
            Class.forName("com.ss.android.ugc.aweme.main.IMainActivity", false, app.classLoader)
        }.getOrNull()
        if (main_type == null || KActivityUtils.getActivities().any {
                main_type.isInstance(it) && !it.isFinishing && !it.isDestroyed
            }) {
            invoke_restart(activity, method)
            return
        }

        // 从模块桌面入口冷开设置时，宿主主页面可能尚未创建。先让原生重启实现能找到主页面。
        val launch = app.packageManager.getLaunchIntentForPackage(app.packageName)
        if (launch == null) {
            KToastUtils.show(activity, "无法打开宿主主页面，请手动结束抖音后再打开")
            return
        }
        val handler = Handler(Looper.getMainLooper())
        val finished = AtomicBoolean(false)
        lateinit var listener: Application.ActivityLifecycleCallbacks
        lateinit var timeout: Runnable
        fun cleanup() {
            app.unregisterActivityLifecycleCallbacks(listener)
            handler.removeCallbacks(timeout)
        }
        listener = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(target: Activity) {
                if (!main_type.isInstance(target) || !finished.compareAndSet(false, true)) return
                cleanup()
                handler.post { invoke_restart(target, method) }
            }
            override fun onActivityCreated(target: Activity, state: Bundle?) = Unit
            override fun onActivityStarted(target: Activity) = Unit
            override fun onActivityPaused(target: Activity) = Unit
            override fun onActivityStopped(target: Activity) = Unit
            override fun onActivitySaveInstanceState(target: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(target: Activity) = Unit
        }
        timeout = Runnable {
            if (finished.compareAndSet(false, true)) {
                cleanup()
                KToastUtils.show(app, "主页面准备超时，请手动结束抖音后再打开")
            }
        }
        app.registerActivityLifecycleCallbacks(listener)
        handler.postDelayed(timeout, 5000L)
        runCatching { activity.startActivity(launch) }.onFailure {
            if (finished.compareAndSet(false, true)) cleanup()
            XplerLog.e(it)
            KToastUtils.show(app, "重启准备失败，请手动结束抖音后再打开")
        }
    }

    private fun invoke_restart(activity: Activity, method: Method) {
        runCatching {
            method.isAccessible = true
            XplerLog.i("[HostRestart] 调用静态重启入口 ${method.declaringClass.name}.${method.name}, pid=${Process.myPid()}")
            method.invoke(null, activity)
        }.onFailure {
            XplerLog.e(it)
            KToastUtils.show(activity.application, "重启失败，请手动结束抖音后再打开")
        }.onSuccess {
            // 真正的重启会结束当前进程；若方法返回，明确提示，不把 Activity 切换报告为重启。
            KToastUtils.show(activity.application, "宿主尚未退出，请手动结束抖音后再打开")
        }
    }
}
