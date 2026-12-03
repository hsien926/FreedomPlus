// Kotlin · XposedBridge.kt · libxposed API 102 兼容层
package io.github.xpler.xapi

import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.Hooker
import java.lang.reflect.Executable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Member
import java.lang.reflect.Method

/**
 * 旧 `XposedBridge` 的最小等价实现，全部落在 libxposed API 102 的
 * `hook(Executable).intercept(Hooker)` 与 `getInvoker(...)` 之上。
 *
 * 之所以保留这一层而不是直接把全部 Hook 改写成拦截链，是为了让 xpler 与业务侧
 * 的 before / after / replace 语义保持原样，避免迁移引入行为差异。
 */
object XposedBridge {

    @JvmField
    var TAG: String = "XplerBridge"

    // 能力探测失败只提示一次，避免每个 Hook 都刷一条日志。
    private val protective_mode_reported = java.util.concurrent.atomic.AtomicBoolean(false)
    private val origin_type_reported = java.util.concurrent.atomic.AtomicBoolean(false)

    fun log(message: String) {
        XposedRuntime.log(Log.INFO, TAG, message)
    }

    fun log(throwable: Throwable) {
        XposedRuntime.log(Log.ERROR, TAG, Log.getStackTraceString(throwable), throwable)
    }

    /** 旧 API 的 `XposedBridge.getXposedVersion()`，现在返回框架实现的 libxposed API 版本。 */
    fun getXposedVersion(): Int = XposedRuntime.apiVersion

    /**
     * Hook 一个方法或构造方法。
     *
     * @return 可用于解 Hook 的句柄；解 Hook 语义与旧 API 一致。
     */
    fun hookMethod(member: Member, callback: XC_MethodHook): XC_MethodHook.Unhook {
        require(member is Executable) { "只能 Hook 方法与构造方法，收到：$member" }
        val builder = XposedRuntime.api.hook(member)
        applyProtectiveMode(builder)
        val handle = builder.intercept(BridgeHooker(callback))
        return XC_MethodHook.Unhook(handle)
    }

    /**
     * 启用 libxposed API 102 的异常保护模式。
     *
     * `ExceptionMode` 是 102 才新增的能力，101 框架的 API 类里没有该枚举/方法。
     * 这里用反射按能力探测：框架支持时保持原有保护语义，不支持时沿用默认异常模式，
     * 避免同一份模块在旧框架上因 NoSuchMethodError 导致所有 Hook 注册失败。
     */
    private fun applyProtectiveMode(builder: XposedInterface.HookBuilder) {
        if (XposedRuntime.apiVersion < 102) return
        runCatching {
            val method = builder.javaClass.methods.firstOrNull {
                it.name == "setExceptionMode" && it.parameterTypes.size == 1
            } ?: return
            val protective = method.parameterTypes[0].getField("PROTECTIVE").get(null)
            method.invoke(builder, protective)
        }.onFailure {
            if (protective_mode_reported.compareAndSet(false, true)) {
                XposedRuntime.log(
                    Log.DEBUG,
                    TAG,
                    "框架未提供 ExceptionMode.PROTECTIVE，沿用默认异常模式: ${it.javaClass.simpleName}: ${it.message}",
                )
            }
        }
    }

    /**
     * 调用方法的原始实现（绕过所有 Hook），等价于旧 API 的 `invokeOriginalMethod`。
     */
    fun invokeOriginalMethod(
        member: Member,
        thisObject: Any?,
        args: Array<out Any?>?,
    ): Any? {
        require(member is Method) { "invokeOriginalMethod 只支持普通方法，收到：$member" }
        return try {
            val invoker = XposedRuntime.api.getInvoker(member)
            applyOriginType(invoker)
            invoker.invoke(thisObject, *(args ?: emptyArray()))
        } catch (e: InvocationTargetException) {
            throw e.cause ?: e
        }
    }

    /**
     * 显式指定调用原始实现（绕过 Hook）。
     *
     * `Invoker.Type` 同样只在 API 102 提供；101 框架的 `invoke()` 本身就是调用原始方法，
     * 因此探测失败时直接保留默认行为，不影响调用语义。
     */
    private fun applyOriginType(invoker: Any) {
        if (XposedRuntime.apiVersion < 102) return
        runCatching {
            val method = invoker.javaClass.methods.firstOrNull {
                it.name == "setType" && it.parameterTypes.size == 1
            } ?: return
            val origin = method.parameterTypes[0].getField("ORIGIN").get(null)
            method.invoke(invoker, origin)
        }.onFailure {
            if (origin_type_reported.compareAndSet(false, true)) {
                XposedRuntime.log(
                    Log.DEBUG,
                    TAG,
                    "框架未提供 Invoker.Type.ORIGIN，沿用默认原始调用: ${it.javaClass.simpleName}: ${it.message}",
                )
            }
        }
    }

    /**
     * 把旧式回调翻译成 libxposed 拦截链。
     */
    private class BridgeHooker(
        private val callback: XC_MethodHook,
    ) : Hooker {

        override fun intercept(chain: XposedInterface.Chain): Any? {
            val param = XC_MethodHook.MethodHookParam(chain)

            if (callback is XC_MethodReplacement) {
                return try {
                    callback.replaceHookedMethod(param)
                } catch (t: Throwable) {
                    reportFailure(param, "replace", t)
                    null
                }
            }

            try {
                callback.beforeHookedMethod(param)
            } catch (t: Throwable) {
                // 旧 API 同样吞掉 before 回调的异常并继续执行原方法。
                reportFailure(param, "before", t)
            }

            if (param.returnEarly) {
                param.throwableValue?.let { throw it }
                return param.resultValue
            }

            try {
                param.setProceededResult(chain.proceed(param.args))
            } catch (t: Throwable) {
                param.throwableValue = t
            }
            param.refreshThisObject()

            try {
                callback.afterHookedMethod(param)
            } catch (t: Throwable) {
                reportFailure(param, "after", t)
            }

            param.throwableValue?.let { throw it }
            return param.resultValue
        }

        private fun reportFailure(
            param: XC_MethodHook.MethodHookParam,
            stage: String,
            throwable: Throwable,
        ) {
            XposedRuntime.log(
                Log.ERROR,
                TAG,
                "$stage 回调异常：${param.method}\n${Log.getStackTraceString(throwable)}",
                throwable,
            )
        }
    }
}
