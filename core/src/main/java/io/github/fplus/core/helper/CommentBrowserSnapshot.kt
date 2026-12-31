// Kotlin · CommentBrowserSnapshot.kt · JVM 11 / Android 7+ · 浏览器共享媒体容器结构识别
package io.github.fplus.core.helper

import java.lang.reflect.Field
import java.lang.reflect.Modifier

/** 只识别构造器明确交付的共享容器，不搜索窗口、列表或任意对象图。 */
object CommentBrowserSnapshot {
    data class Binding(val holder: Any, val field: Field) {
        fun current(): Any? = CommentMediaResolver.value_of(holder, field)
    }

    fun resolve(arguments: List<Any>, media_type: Class<*>): Binding? {
        val candidates = arguments.distinctBy { System.identityHashCode(it) }.mapNotNull { holder ->
            val fields = CommentMediaResolver.fields_of(holder).filter {
                !Modifier.isStatic(it.modifiers) && it.type == media_type
            }
            fields.singleOrNull()?.let { Binding(holder, it) }
        }
        return candidates.singleOrNull()
    }

    fun current(holder: Any, field: Field, media_type: Class<*>): Any? =
        CommentMediaResolver.value_of(holder, field)?.takeIf(media_type::isInstance)
}
