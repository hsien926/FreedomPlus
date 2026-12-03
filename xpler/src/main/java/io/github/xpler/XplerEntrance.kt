// Kotlin · XplerEntrance.kt · Android API 24+ / libxposed API 102 · JDK 17
package io.github.xpler

import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam
import io.github.xpler.core.XplerHelper
import io.github.xpler.core.XplerLog
import io.github.xpler.core.XplerModule
import io.github.xpler.core.entrance.ApplicationHookStart
import io.github.xpler.core.entrance.DefaultHookStart
import io.github.xpler.core.entrance.HookStart
import io.github.xpler.core.hookClass
import io.github.xpler.loader.injectClassLoader
import io.github.xpler.core.proxy.LoadParam
import io.github.xpler.core.thisApplication
import io.github.xpler.xapi.XC_LoadPackage
import io.github.xpler.xapi.XposedBridge
import io.github.xpler.xapi.XposedRuntime

/**
 * 模块入口基类。
 *
 * 由旧 `IXposedHookLoadPackage` + `IXposedHookZygoteInit` 迁移到 libxposed API 102 的
 * [XposedModule]：
 * - `initZygote(StartupParam.modulePath)` → [onModuleLoaded]，模块路径改取
 *   `getModuleApplicationInfo().sourceDir`；
 * - `handleLoadPackage(XC_LoadPackage.LoadPackageParam)` → [onPackageLoaded]，用
 *   [XC_LoadPackage.LoadPackageParam] 兼容结构还原原有字段，子类（HookInit）逻辑无需改写。
 */
abstract class XplerEntrance : XposedModule() {
    private val loadParamConstructor = LoadParam::class.java.getDeclaredConstructor(XC_LoadPackage.LoadPackageParam::class.java)
        .apply { isAccessible = true }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        // 框架在调用本回调前已完成 attachFramework，此后 hook / log 均可用。
        XposedRuntime.attach(this, param.processName)
        XplerModule.initModule(modulePath())
    }

    override fun onPackageLoaded(param: PackageLoadedParam) {
        val lpparam = XC_LoadPackage.LoadPackageParam(
            packageName = param.packageName,
            // 现代 API 的 PackageLoadedParam 不提供进程名，进程名在 onModuleLoaded 中取得。
            processName = XposedRuntime.processName,
            classLoader = param.defaultClassLoader,
            appInfo = param.applicationInfo,
            isFirstApplication = param.isFirstPackage,
        )
        handleLoadPackage(lpparam)
    }

    /**
     * 与旧 `IXposedHookLoadPackage.handleLoadPackage` 等价的回调，子类可覆盖。
     */
    open fun handleLoadPackage(lp: XC_LoadPackage.LoadPackageParam) {
        if (this !is HookStart) {
            XposedBridge.log(IllegalArgumentException("You must implement the `HookStart` sub-level interface."))
            return
        }

        val xplerParam = loadParamConstructor.newInstance(lp)

        // init module status
        if (xplerParam.packageName == this.modulePackage) {
            initModule(xplerParam)
            return
        }

        // hook entrance
        when (this) {
            is ApplicationHookStart -> applicationHookStart(xplerParam, this)
            is DefaultHookStart -> defaultHookStart(xplerParam, this)
        }
    }

    // module status hook!!
    private fun initModule(param: LoadParam) {
        param.hookClass(XplerState::class.java)
            .method("isEnabled") {
                onAfter {
                    XplerLog.d("isEnabled")
                    setResult(true)
                }
            }
            .method("getVersion") {
                onAfter {
                    setResult(XposedRuntime.apiVersion)
                }
            }
            .method("getFramework") {
                onAfter {
                    setResult(XposedRuntime.frameworkName)
                }
            }
    }

    // ApplicationHookStart
    private fun applicationHookStart(
        param: LoadParam,
        start: ApplicationHookStart,
    ) {
        val scopes = start.scopes
        val scopePackageNames = scopes.map { it.packageName }

        // compare package name
        if (!scopePackageNames.contains(param.packageName)) {
            return
        }

        // host application
        scopes.forEach { scope ->
            // filter package name
            if (scope.packageName != param.packageName) {
                return@forEach
            }

            // filter process name
            if (!scope.processName.isNullOrEmpty() && scope.processName != param.processName) {
                return@forEach
            }

            if (scope.applicationClassName.isEmpty()) {
                XposedBridge.log(IllegalArgumentException("This scope provided application class name it's empty."))
                return@forEach
            }

            // 注意：xpler 上下文原本在 onCreate onBefore 里初始化，但 Vector 引擎在部分宿主
            // （如抖音 41.x）上回调 handleLoadPackage 时 Application 已创建完毕，onCreate 永远
            // 不会再触发；因此挂载阶段直接初始化，保证后续逻辑在两种时机下都能拿到 lparam。
            XplerHelper.initLoadParam(param)
            injectClassLoader(param, param.classLoader)
            runCatching {
                param.hookClass(scope.applicationClassName, param.classLoader)
                    .method("onCreate") {
                        onBefore {
                            XplerLog.isXposed(true) // default output of logs to xposed
                            val application = thisApplication
                            start.onCreateBefore(param, application)
                        }
                        onAfter {
                            val application = thisApplication
                            start.onCreateAfter(param, application)
                        }
                    }
                android.util.Log.i("FreedomPlusDebug", "Application hook 挂载完成")
            }.onFailure {
                android.util.Log.e("FreedomPlusDebug", "Application hook 失败: ${it.javaClass.name}: ${it.message}")
            }
        }
    }

    // DefaultHookStart
    private fun defaultHookStart(
        param: LoadParam,
        start: DefaultHookStart,
    ) {
        XplerLog.isXposed(true) // default output of logs to xposed
        XplerHelper.initLoadParam(param)
        start.loadPackage(param)
    }

    /** 模块 APK 路径：旧 `StartupParam.modulePath` 的等价来源。 */
    private fun modulePath(): String {
        return runCatching { getModuleApplicationInfo()?.sourceDir }.getOrNull().orEmpty()
    }
}
