package io.github.fplus.plugin.proxy.v1

import android.annotation.SuppressLint
import android.app.Application
import android.app.Instrumentation
import android.content.ComponentName
import android.content.Intent
import io.github.fplus.plugin.proxySingle
import io.github.xpler.core.XplerLog
import io.github.xpler.xapi.XC_MethodHook
import io.github.xpler.xapi.XposedBridge

object PluginBridge {
    // 记录 stub（关于页）类名，供 ensureHooked 在任意时机重挂代理
    private var stub_activity: String? = null
    private var hooked_application: Application? = null

    // 挂载时的代理引用（重挂时更新），用于检测是否被宿主覆盖
    private var mounted_instrumentation: Instrumentation? = null

    private var mounted_package_manager: Any? = null

    /** 框架级 newActivity 兜底只会挂一次 */
    private val framework_hook_installed = java.util.concurrent.atomic.AtomicBoolean(false)

    // Activity 启动监听：execStartActivity 是插件代理中被验证最稳定的一环，
    // 供模块功能感知「某个宿主 Activity 已被启动」这一可靠时机
    private val launch_listeners = mutableMapOf<String, () -> Unit>()

    /** 注册 Activity 启动监听：目标 Activity 开始启动时在主线程回调一次后自动移除 */
    fun onceActivityLaunched(activityClassName: String, callback: () -> Unit) {
        launch_listeners[activityClassName] = callback
    }

    internal fun dispatchActivityLaunched(className: String?) {
        if (className == null) return
        val callback = launch_listeners.remove(className) ?: return
        runCatching { callback() }.onFailure { it.printStackTrace() }
    }

    fun init(application: Application, stubActivity: Class<*>) {
        init(application, stubActivity.name)
    }

    fun init(application: Application, stubActivity: String) {
        stub_activity = stubActivity
        hooked_application = application
        hookPackageManager(application, stubActivity)
        hookInstrumentation(application, stubActivity)
        hookFrameworkNewActivity()
    }

    /**
     * 在 `Instrumentation.newActivity` 上再挂一层框架级兜底。
     *
     * 实例代理（[PluginInstrumentation]）可能被宿主在「startActivity 之后、实例化之前」
     * 重新包掉，导致 stub 被原样创建出来（用户看到的是抖音「关于」页）。
     * 这里直接 Hook 框架方法，不依赖当前 `mInstrumentation` 是谁：
     * Intent 里带代理标记时返回模块 Activity，覆盖所有 Instrumentation 子类。
     */
    private fun hookFrameworkNewActivity() {
        if (!framework_hook_installed.compareAndSet(false, true)) return
        runCatching {
            val method = Instrumentation::class.java.getDeclaredMethod(
                "newActivity",
                ClassLoader::class.java,
                String::class.java,
                Intent::class.java,
            )
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val className = param.args.getOrNull(1) as? String ?: return
                    val intent = param.args.getOrNull(2) as? Intent ?: return
                    val stub = stub_activity ?: return
                    val activity = PluginInstrumentation.resolvePluginActivity(intent, className, stub) ?: return
                    param.result = activity
                }
            })
            XplerLog.i("plugin: 已挂载 Instrumentation.newActivity 兜底")
        }.onFailure {
            XplerLog.e("plugin: 挂载 newActivity 兜底失败 ${it.javaClass.name}: ${it.message}")
        }
    }

    /**
     * 检查并重挂插件代理。
     *
     * 背景：抖音 41.x 启动后期会重写 ActivityThread 的 mInstrumentation 等字段，
     * 模块初始化时挂上的代理可能被覆盖（表现为：模块设置点进去变成了抖音关于页——
     * execStartActivity 的 intent 改写生效了，但 newActivity 阶段的类替换代理已被覆盖）。
     * 在使用设置入口前调用本方法，确保代理处于在位状态。
     */
    fun ensureHooked() {
        val application = hooked_application ?: return
        val stub = stub_activity ?: return
        hookFrameworkNewActivity()
        runCatching {
            val activityThreadClazz = Class.forName("android.app.ActivityThread")
            val activityThreadObj = activityThreadClazz.getDeclaredMethod("currentActivityThread").apply {
                isAccessible = true
            }.invoke(null) ?: return

            // Instrumentation 代理检查与重挂：比对当前引用与挂载时保存的引用是否一致
            val mInstrumentationField = activityThreadClazz.getDeclaredField("mInstrumentation").apply {
                isAccessible = true
            }
            val current = mInstrumentationField.get(activityThreadObj)
            if (current !== mounted_instrumentation) {
                hookInstrumentation(application, stub)
            }

            // PackageManager 代理检查与重挂：比对当前引用与挂载时保存的代理引用是否一致
            val sPackageManagerField = activityThreadClazz.getDeclaredField("sPackageManager").apply {
                isAccessible = true
            }
            val sPackageManager = sPackageManagerField.get(null)
            if (sPackageManager !== mounted_package_manager) {
                hookPackageManager(application, stub)
            }
        }.onFailure {
            // 反射重挂失败不能静默：这正是「设置页退化成 About 页」需要定位的场景
            XplerLog.e("plugin: ensureHooked 重挂失败 ${it.javaClass.name}: ${it.message}")
        }
    }

    /**
     * 动态代理 Instrumentation
     * @url https://github.com/androidmalin/AndroidComponentPlugin/blob/develop_kotlin/pluingImpl/src/main/java/com/malin/plugin/impl/HookInstrumentation.kt#L32
     */
    @SuppressLint("DiscouragedPrivateApi", "PrivateApi")
    private fun hookInstrumentation(
        application: Application,
        subActivityClassName: String,
    ) {
        // 1.from ContextImpl get mMainThread field value (ActivityThread obj)
        // 2.from ActivityThread get mInstrumentation field (Instrumentation obj)
        // 3.replace ActivityThread  mInstrumentation field value use make a Instrumentation instance
        try {
            // 1.ContextImpl-->mMainThread
            // package android.app
            // class ContextImpl
            val contextImplClazz = Class.forName("android.app.ContextImpl")

            // final @NonNull ActivityThread mMainThread;
            val mMainThreadField = contextImplClazz.getDeclaredField("mMainThread").also { it.isAccessible = true }

            // 2.get ActivityThread Object from ContextImpl
            val activityThreadObj = mMainThreadField.get(application.baseContext)

            // 3.mInstrumentation Object
            val activityThreadClazz = Class.forName("android.app.ActivityThread")

            // Instrumentation mInstrumentation;
            val mInstrumentationField = activityThreadClazz.getDeclaredField("mInstrumentation")
                .also { it.isAccessible = true }
            val mInstrumentationObj = mInstrumentationField.get(activityThreadObj) as Instrumentation

            // 已是插件代理则跳过，避免叠层包裹丢失原实现引用
            if (mInstrumentationObj is PluginInstrumentation) return

            // 4.reset set value
            val proxy = PluginInstrumentation(mInstrumentationObj, subActivityClassName)
            mounted_instrumentation = proxy
            mInstrumentationField.set(activityThreadObj, proxy)
        } catch (e: IllegalAccessException) {
            e.printStackTrace()
        } catch (e: NoSuchFieldException) {
            e.printStackTrace()
        } catch (e: ClassNotFoundException) {
            e.printStackTrace()
        }
    }

    /**
     * 未注册的Activity代理替换后虽然能够成功跳转, 但是会有一个[android.content.pm.PackageManager.NameNotFoundException]异常.
     * 在 Android 13 中会有一个[android.app.ApplicationPackageManager#getActivityInfo()]获取到ActivityInfo的操作(低版本不一样, 未作适配),
     * 这里需要再对其进行欺骗
     */
    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun hookPackageManager(
        application: Application,
        stubActivityClassName: String,
    ) {
        try {
            // 获取到 ActivityThread 中的静态字段 sPackageManager 一个静态的 IPackageManager
            val atClazz = Class.forName("android.app.ActivityThread")
            val sPackageManagerField = atClazz.getDeclaredField("sPackageManager")
                .also { it.isAccessible = true }
            val sPackageManager = sPackageManagerField.get(null)

            // 动态代理 IPackageManager
            val ipm = Class.forName("android.content.pm.IPackageManager")
            val proxy = proxySingle(sPackageManager!!, ipm.classLoader!!, ipm) { _, method, args ->
                if (method.name == "getActivityInfo") {
                    args?.forEachIndexed { index, _ ->
                        if (args[index] is ComponentName) {
                            args[index] = ComponentName(application.packageName, stubActivityClassName)
                        }
                    }
                }
            }

            // 替换
            mounted_package_manager = proxy
            sPackageManagerField.set(sPackageManager, proxy)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
