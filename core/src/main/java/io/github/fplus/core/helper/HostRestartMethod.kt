// Kotlin · HostRestartMethod.kt · JVM 11 / Android 7+ · 唯一静态宿主重启签名
package io.github.fplus.core.helper

import java.lang.reflect.Method
import java.lang.reflect.Modifier

internal object HostRestartMethod {
    fun select(type: Class<*>?, context_type: Class<*>): Method? = runCatching {
        type?.declaredMethods?.filter {
            Modifier.isStatic(it.modifiers) && it.returnType == Void.TYPE &&
                it.parameterTypes.contentEquals(arrayOf(context_type))
        }?.singleOrNull()
    }.getOrNull()
}
