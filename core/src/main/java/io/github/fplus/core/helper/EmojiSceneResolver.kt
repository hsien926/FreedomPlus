// Kotlin · EmojiSceneResolver.kt · JVM 11 / Android 调用层 · 表情场景枚举结构识别
package io.github.fplus.core.helper

import java.lang.reflect.Field
import java.lang.reflect.Modifier

internal object EmojiSceneResolver {
    data class Result(val comment: Boolean?, val diagnostic: String? = null)

    fun resolve(options: Any): Result = runCatching { resolve_fields(options) }.getOrElse {
        Result(null, "EmojiSceneResolver: ${options.javaClass.name}: ${it.javaClass.simpleName}: ${it.message}")
    }

    private fun resolve_fields(options: Any): Result {
        val fields = generateSequence(options.javaClass as Class<*>?) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }
            .toList()
        // 41.x 的 LJJII 与 38.6 的 LJJIII 只在枚举结构吻合时才作为快速路径。
        for (name in listOf("LJJII", "LJJIII")) {
            val field = fields.firstOrNull { it.name == name && is_scene_type(it.type) } ?: continue
            return read_scene(options, field)
        }
        val candidates = fields.filter { is_scene_type(it.type) }
        if (candidates.size == 1) return read_scene(options, candidates.single())
        return Result(null, "EmojiSceneResolver: ${options.javaClass.name}: " +
            "expected one COMMENT scene enum, candidates=${candidates.map { it.name }}, " +
            "fields=${fields.joinToString { "${it.name}:${it.type.name}" }}")
    }

    private fun is_scene_type(type: Class<*>): Boolean = type.isEnum &&
        type.enumConstants?.any { (it as Enum<*>).name == "COMMENT" } == true

    private fun read_scene(options: Any, field: Field): Result = runCatching {
        field.isAccessible = true
        val scene = field.get(options) as? Enum<*>
            ?: return Result(null, "EmojiSceneResolver: ${options.javaClass.name}.${field.name} is null")
        Result(scene.name == "COMMENT")
    }.getOrElse {
        Result(null, "EmojiSceneResolver: ${options.javaClass.name}.${field.name}: ${it.javaClass.simpleName}: ${it.message}")
    }
}
