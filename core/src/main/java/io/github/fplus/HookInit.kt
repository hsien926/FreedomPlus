// Kotlin · HookInit.kt · Android API 24+ / LSPosed API 82 · JDK 17
package io.github.fplus

import android.app.Activity
import android.app.Application
import android.os.Bundle
import io.github.xpler.xapi.XC_MethodHook
import io.github.xpler.xapi.XposedBridge
import io.github.xpler.xapi.XposedHelpers
import io.github.xpler.xapi.XC_LoadPackage
import io.github.fplus.core.hook.DouYinMain
import io.github.fplus.core.hook.HPowerKeeperHighRefreshRate
import io.github.fplus.core.helper.HighRefreshSyncPolicy
import io.github.xpler.XplerEntrance
import io.github.xpler.core.XplerLog
import io.github.xpler.core.entrance.ApplicationHookStart
import io.github.xpler.core.proxy.LoadParam

class HookInit : XplerEntrance(), ApplicationHookStart {

    override val modulePackage: String
        get() = Constant.modulePackage

    override val scopes: Set<ApplicationHookStart.Scope>
        get() = Constant.scopes

    override fun handleLoadPackage(lp: XC_LoadPackage.LoadPackageParam) {
        // Vector 引擎注入上下文污染的修正：在本机环境实测，抖音进程内回调 handleLoadPackage 时
        // lp.packageName 可能被填成同进程注入的其它组件包（如 com.miui.contentcatcher），
        // 导致所有「按包名匹配」的逻辑（作用域/作用程判断）永远不成立，模块整体失效。
        // 用 processName（实测稳定正确）反向修正 packageName。
        if (lp.processName == "com.ss.android.ugc.aweme" && lp.packageName != lp.processName) {
            lp.packageName = lp.processName
        }
        if (lp.packageName == HighRefreshSyncPolicy.powerkeeper_package) {
            if (lp.processName == lp.packageName) {
                // 此分支不运行抖音插件、资源注入、MMKV或DexKit初始化。
                HPowerKeeperHighRefreshRate.install(lp.classLoader)
            }
            return
        }
        super.handleLoadPackage(lp)
        ensureInitByMainThread(lp)
        installLateEntry(lp)
    }

    /**
     * 无 hook 锚的初始化兜底（主线程异步消息）。
     *
     * 背景：LSPosed 的 Vector 引擎在抖音 41.x + SafeModeV4 环境下，handleLoadPackage 内
     * 挂载的 hook（无论 framework 类还是宿主类）可能「挂载成功但运行时不回调」，
     * 导致常规的 Application.onCreate 锚点失效、模块整体不启动。
     *
     * 这里不依赖任何 hook 回调：向主线程消息队列投递**异步消息**（isAsynchronous）。
     * 抖音启动期会在主线程挂同步屏障，普通同步消息会被屏障阻塞到屏障移除（时灵时不灵
     * 的根源）；异步消息不受屏障影响，bindApplication 完成后必然执行。
     * 与 hook 锚点由 [DouYinMain.ensureInit] 幂等保护，互不冲突。
     */
    private fun ensureInitByMainThread(lp: XC_LoadPackage.LoadPackageParam) {
        // 只处理主抖音进程
        if (lp.packageName != "com.ss.android.ugc.aweme") return
        if (lp.processName != lp.packageName) return

        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        // 尽早投递：Android 17 上模块入口可能在 MainActivity 首次 onResume 之后才到达，
        // 初始化越晚，HMainActivity 越容易错过宿主的 onResume（分享链接下载失效）。
        // 首个检查 300ms 即开始，ensureInit 内部会按宿主 ClassLoader 就绪情况重试；
        // 后续几次投递作为兜底，重复触发由 ensureInit 幂等吸收。
        for (delay in longArrayOf(300L, 1500L, 4000L, 10000L)) {
            val msg = android.os.Message.obtain(handler) {
                runCatching {
                    val activityThread = XposedHelpers.findClass("android.app.ActivityThread", null)
                    val app = XposedHelpers.callStaticMethod(activityThread, "currentApplication") as? Application
                    if (app != null) {
                        DouYinMain.ensureInit(app)
                    }
                }.onFailure {
                    XplerLog.e(it)
                }
            }
            msg.isAsynchronous = true
            handler.sendMessageDelayed(msg, delay)
        }
    }

    /**
     * 启动兜底。
     *
     * 背景：LSPosed 的 Vector 引擎在抖音 41.x 上，handleLoadPackage 回调时宿主 Application
     * 可能已创建完毕，`Application.onCreate` hook 挂上后永远不会被回调
     * （40.x 及以下走 Application hook，不受影响）。
     *
     * 因此再挂一个「宿主自身类」的触发器：`AwemeHostApplication.attachBaseContext`——
     * 宿主自声明方法，时机早于一切业务初始化；配合主线程异步消息兜底
     * （[ensureInitByMainThread]）三路触发，均由 [DouYinMain.ensureInit] 幂等保护。
     */
    private fun installLateEntry(lp: XC_LoadPackage.LoadPackageParam) {
        // 只处理主抖音进程；极速版/直播版仍走各自的 Application hook（或后续按需扩展）
        if (lp.packageName != "com.ss.android.ugc.aweme") return
        if (lp.processName != lp.packageName) return

        // 宿主 Application.attachBaseContext：可靠锚点（本 hook 挂载早于该方法执行）
        runCatching {
            val appClass = XposedHelpers.findClass(
                "com.ss.android.ugc.aweme.app.host.AwemeHostApplication", lp.classLoader,
            )
            XposedHelpers.findAndHookMethod(
                appClass, "attachBaseContext", android.content.Context::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val app = param.thisObject as? Application ?: return
                        DouYinMain.ensureInit(app)
                    }
                },
            )
        }.onFailure {
            XplerLog.e(it)
        }
    }

    override fun onCreateBefore(lparam: LoadParam, hostApp: Application) = Unit

    override fun onCreateAfter(lparam: LoadParam, hostApp: Application) {
        DouYinMain.ensureInit(hostApp)
    }
}
