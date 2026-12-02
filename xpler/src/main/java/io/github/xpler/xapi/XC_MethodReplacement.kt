// Kotlin · XC_MethodReplacement.kt · libxposed API 102 兼容层
package io.github.xpler.xapi

/**
 * 完全替换原方法的回调，等价于旧 API 的 `XC_MethodReplacement`。
 *
 * 兼容层在拦截链中直接返回 [replaceHookedMethod] 的结果，不会调用 `chain.proceed()`。
 */
abstract class XC_MethodReplacement : XC_MethodHook() {

    abstract fun replaceHookedMethod(param: MethodHookParam): Any?
}
