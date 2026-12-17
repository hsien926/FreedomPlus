// Kotlin · EmojiSourceSnapshot.kt · JVM / Android 24+ · 表情动态/静态源快照
package io.github.fplus.core.hook.logic

import io.github.fplus.core.helper.CommentMediaResolver

internal object EmojiSourceSnapshot {
    /** options 中可能同时有缩略图 UrlModel 和完整 Emoji；先读取明确的动态字段，再保留其余候选。 */
    fun urls(target: Any?): List<String> {
        if (target == null) return emptyList()
        val objects = listOf(target) + CommentMediaResolver.fields_of(target).mapNotNull { field ->
            CommentMediaResolver.value_of(target, field)?.takeIf {
                it.javaClass.name.endsWith(".Emoji") || it.javaClass.name.endsWith(".BaseEmoji")
            }
        }.flatMap { value -> listOf(value) + listOfNotNull(CommentMediaResolver.named_value(value, "detailEmoji")) }
        fun model_urls(value: Any?): List<String> = if (value == null) emptyList() else
            listOf("urlList", "url_list").flatMap { name ->
                CommentMediaResolver.urls(CommentMediaResolver.named_value(value, name))
            }
        val animated = objects.flatMap { item -> listOf("animateUrl", "animate_url").flatMap {
            model_urls(CommentMediaResolver.named_value(item, it))
        } }
        val other = objects.flatMap { item -> CommentMediaResolver.fields_of(item).flatMap { field ->
            val value = CommentMediaResolver.value_of(item, field)
            if (field.name in setOf("staticUrl", "static_url")) emptyList() else model_urls(value)
        } }
        val still = objects.flatMap { item -> listOf("staticUrl", "static_url").flatMap {
            model_urls(CommentMediaResolver.named_value(item, it))
        } }
        return (animated + other + still).distinct().toList()
    }
}
