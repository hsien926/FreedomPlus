// Kotlin · XposedBridge.kt · libxposed API 102 兼容层
package io.github.xpler.xapi

import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.Hooker
import io.github.libxposed.api.XposedInterface.Invoker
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
        val handle = XposedRuntime.api
            .hook(member)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept(BridgeHooker(callback))
        return XC_MethodHook.Unhook(handle)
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
            XposedRuntime.api.getInvoker(member)
                .setType(Invoker.Type.ORIGIN)
                .invoke(thisObject, *(args ?: emptyArray()))
        } catch (e: InvocationTargetException) {
            throw e.cause ?: e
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
