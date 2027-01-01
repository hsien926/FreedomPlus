// Kotlin · LongPressListenerDiscovery.kt · JVM 11 / Android API 24 · 仅缓存字段，不缓存监听对象
package io.github.fplus.core.helper

import java.lang.reflect.Field
import java.lang.reflect.Modifier

internal class LongPressListenerDiscovery(private val stop_class: Class<*>) {
    private val candidate_fields = mutableMapOf<Class<*>, List<Field>>()

    fun listeners(owner: Any): List<Pair<Field, Any>> {
        val fields = candidate_fields.getOrPut(owner.javaClass) { discoverFields(owner.javaClass) }
        // 每次读取当前实例，覆盖 View 复用、监听器替换和延迟赋值；不持有 View 或监听器。
        return fields.mapNotNull { field ->
            runCatching { field.get(owner) }.getOrNull()?.let { field to it }
        }
    }

    private fun discoverFields(type: Class<*>): List<Field> {
        val fields = mutableListOf<Field>()
        var current: Class<*>? = type
        while (current != null && current != stop_class && current != Any::class.java) {
            current.declaredFields.forEach { field ->
                val field_type = field.type
                if (!Modifier.isStatic(field.modifiers) && field_type.isInterface &&
                    isHostType(field_type.name) && LongPressListenerMethods.hasCallback(field_type)) {
                    field.isAccessible = true
                    fields.add(field)
                }
            }
            current = current.superclass
        }
        return fields
    }

    private fun isHostType(name: String): Boolean =
        listOf("android.", "androidx.", "java.", "javax.", "kotlin.").none(name::startsWith)
}
