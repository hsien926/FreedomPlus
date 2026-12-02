// Kotlin · XC_MethodHook.kt · libxposed API 102 兼容层
package io.github.xpler.xapi

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Member

/**
 * 旧 `XposedBridge` 回调模型在 libxposed API 102 上的等价实现。
 *
 * 语义与旧 API 保持一致：
 * - `beforeHookedMethod` 中调用 `setResult` / `setThrowable` 会跳过原方法，且不再回调 `afterHookedMethod`；
 * - `afterHookedMethod` 中改写 `result` / `throwable` 会改变最终返回值或抛出物；
 * - `param.args` 可在 before 中原地修改，修改后的实参用于调用原方法。
 */
open class XC_MethodHook {

    open fun beforeHookedMethod(param: MethodHookParam) {}

    open fun afterHookedMethod(param: MethodHookParam) {}

    /**
     * 一次 Hook 的句柄，等价于旧 API 的 `XC_MethodHook.Unhook`。
     */
    class Unhook internal constructor(
        private val handle: XposedInterface.HookHandle,
    ) {
        val hookedMethod: Member
            get() = handle.executable

        fun unhook() {
            handle.unhook()
        }
    }

    /**
     * Hook 回调参数。由兼容层在拦截链中构造，业务侧只读改写。
     */
    class MethodHookParam internal constructor(
        private val chain: XposedInterface.Chain,
    ) {
        var method: Member = chain.executable

        var thisObject: Any? = runCatching { chain.thisObject }.getOrNull()

        var args: Array<Any?> = chain.args.toTypedArray()

        /** 是否已经通过 [setResult] / [setThrowable] 提前结束原方法调用。 */
        internal var returnEarly: Boolean = false

        internal var resultValue: Any? = null

        internal var throwableValue: Throwable? = null

        var result: Any?
            get() = resultValue
            set(value) {
                resultValue = value
                throwableValue = null
                returnEarly = true
            }

        var throwable: Throwable?
            get() = throwableValue
            set(value) {
                throwableValue = value
                resultValue = null
                returnEarly = true
            }

        fun hasThrowable(): Boolean = throwableValue != null

        @get:Throws(Throwable::class)
        val resultOrThrowable: Any?
            get() {
                throwableValue?.let { throw it }
                return resultValue
            }

        // setResult / setThrowable 由 result / throwable 的可写属性生成，
        // Kotlin 侧写 `param.result = x` 即等价于旧 API 的 `param.setResult(x)`。

        /** 记录原方法真实返回值，不触发提前返回语义（内部使用）。 */
        internal fun setProceededResult(value: Any?) {
            resultValue = value
        }

        /** 刷新 `this` 指针：构造方法在 `proceed` 之后才拿到实例。 */
        internal fun refreshThisObject() {
            thisObject = runCatching { chain.thisObject }.getOrNull() ?: thisObject
        }
    }
}
