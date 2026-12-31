// Kotlin · LongPressListenerMethods.kt · JVM 11 / Android API 24 · 长按监听签名与继承解析
package io.github.fplus.core.helper

import java.lang.reflect.Method
import java.lang.reflect.Modifier

object LongPressListenerMethods {
    private fun matches(method: Method): Boolean =
        !Modifier.isStatic(method.modifiers) &&
            method.returnType == Void.TYPE &&
            method.parameterTypes.contentEquals(arrayOf(Float::class.javaPrimitiveType, Float::class.javaPrimitiveType))

    fun hasCallback(type: Class<*>): Boolean = type.methods.any(::matches) ||
        type.declaredMethods.any(::matches)

    fun callbacks(type: Class<*>): List<Method> {
        val methods = linkedMapOf<String, Method>()
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            current.declaredMethods.filter(::matches).forEach { method ->
                // 子类覆盖优先，避免同一个回调在父类与子类重复挂接。
                methods.putIfAbsent(method.name, method)
            }
            current = current.superclass
        }
        type.methods.filter(::matches).forEach { methods.putIfAbsent(it.name, it) }
        return methods.values.filterNot { Modifier.isAbstract(it.modifiers) }
    }
}
