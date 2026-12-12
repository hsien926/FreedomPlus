// Kotlin · CommentMediaResolver.kt · JVM 11 / Android 7+ · 评论媒体字段解析
package io.github.fplus.core.helper

import java.lang.reflect.Field
import java.lang.reflect.Modifier

object CommentMediaResolver {
    fun fields_of(target: Any): List<Field> {
        val fields = mutableListOf<Field>()
        var type: Class<*>? = target.javaClass
        while (type != null && type != Any::class.java) {
            val current = type
            fields += runCatching { current.declaredFields.filterNot { Modifier.isStatic(it.modifiers) } }
                .getOrDefault(emptyList())
            type = current.superclass
        }
        return fields
    }

    fun value_of(target: Any, field: Field): Any? = runCatching {
        field.isAccessible = true
        field.get(target)
    }.getOrNull()

    fun named_value(target: Any, name: String): Any? = fields_of(target)
        .firstOrNull { it.name == name }?.let { value_of(target, it) }

    fun urls(value: Any?): List<String> = (value as? List<*>)?.filterIsInstance<String>()
        ?.map { it.trim() }?.filter { it.startsWith("https://") || it.startsWith("http://") }
        ?.distinct() ?: emptyList()

    private fun named_urls(target: Any, names: List<String>): List<String> = names
        .firstNotNullOfOrNull { name -> urls(named_value(target, name)).takeIf { it.isNotEmpty() } }
        ?: emptyList()

    fun image_urls(image: Any): List<String> {
        // ImageUrlStruct 直接持有 List；CommentImageStruct 则包裹 UrlModel。
        // 图文作品优先取 urlList（展示原图），downloadUrlList 是官方「保存本地」的带水印版本，
        // 只在 urlList 缺失时兜底。
        named_urls(image, listOf("urlList", "downloadUrlList")).takeIf { it.isNotEmpty() }?.let { return it }
        for (name in listOf("originUrl", "downloadUrl", "mediumUrl", "cropUrl", "thumbUrl")) {
            val model = named_value(image, name) ?: continue
            named_urls(model, listOf("urlList", "url_list")).takeIf { it.isNotEmpty() }?.let { return it }
        }
        return fields_of(image).firstNotNullOfOrNull { field ->
            val candidate = value_of(image, field) ?: return@firstNotNullOfOrNull null
            if (candidate.javaClass.name.endsWith("CommentImageLiveVideoStruct")) return@firstNotNullOfOrNull null
            named_urls(candidate, listOf("urlList", "url_list")).takeIf { it.isNotEmpty() }
        } ?: emptyList()
    }

    fun comment_motion(image: Any): CommentMotion? {
        // 抖音 41.3.0：CommentImageStruct.g -> live_video；b -> url_list；a -> vid。
        val video = listOf("liveVideo", "live_video", "g").firstNotNullOfOrNull { field ->
            named_value(image, field)?.takeIf(::is_comment_motion)
        } ?: fields_of(image).mapNotNull { field ->
            value_of(image, field)?.takeIf(::is_comment_motion)
        }.distinct().singleOrNull() ?: return null
        val video_id = listOf("vid", "a").firstNotNullOfOrNull { field ->
            (named_value(video, field) as? String)?.takeIf { it.isNotBlank() }
        }
        val origin_urls = listOf("originUrl", "a", "downloadUrl", "f").flatMap { field ->
            named_value(image, field)?.let { model -> named_urls(model, listOf("urlList", "url_list")) }.orEmpty()
        }.distinct()
        return CommentMotion(video_id, named_urls(video, listOf("urlList", "url_list", "b")), origin_urls)
    }

    private fun is_comment_motion(value: Any): Boolean =
        value.javaClass.name.endsWith("CommentImageLiveVideoStruct")
}
