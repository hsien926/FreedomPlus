// Kotlin · VoiceMediaIdentity.kt · JVM 11 / Android 7+ · 评论语音的精确媒体身份
package io.github.fplus.core.helper

import java.lang.reflect.Modifier
import java.net.URI

/** 只能由同一语音结构体及其自带 VOD 证据构建。 */
class VoiceMediaSource private constructor(val vid: String, val url: String) {
    companion object {
        fun from_vod(struct_vid: String?, vod_vid: String?, main_url: String?, backup_url: String?): VoiceMediaSource? {
            val identity = VoiceMediaIdentity.valid_vid(struct_vid) ?: return null
            if (identity != VoiceMediaIdentity.valid_vid(vod_vid)) return null
            val url = VoiceMediaIdentity.http_url(main_url)
                ?: VoiceMediaIdentity.http_url(backup_url)
                ?: return null
            return VoiceMediaSource(identity, url)
        }
    }
}

object VoiceMediaIdentity {
    fun valid_vid(value: String?): String? {
        if (value.isNullOrEmpty() || value.length > 128) return null
        return value.takeIf { text -> text.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' } }
    }

    fun http_url(value: String?): String? {
        if (value.isNullOrBlank() || value != value.trim()) return null
        return runCatching {
            val uri = URI(value)
            value.takeIf {
                (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) &&
                    !uri.host.isNullOrBlank() && uri.rawUserInfo == null && uri.rawFragment == null
            }
        }.getOrNull()
    }

    /** 只认有语义的 getVid / vid 字段，不按字符串形状猜测混淆字段。冲突时拒绝。 */
    fun read_struct_vid(audio: Any): String? {
        val candidates = mutableSetOf<String>()
        runCatching {
            audio.javaClass.methods.firstOrNull {
                it.name == "getVid" && it.parameterTypes.isEmpty() &&
                    it.returnType == String::class.java && !Modifier.isStatic(it.modifiers)
            }?.let { getter ->
                getter.isAccessible = true
                valid_vid(getter.invoke(audio) as? String)?.let(candidates::add)
            }
        }
        for (field in string_fields(audio)) {
            if (field.name != "vid" && !has_vid_annotation(field)) continue
            runCatching {
                field.isAccessible = true
                valid_vid(field.get(audio) as? String)?.let(candidates::add)
            }
        }
        return candidates.singleOrNull()
    }

    /** JSON 候选仅来自当前结构体自身的字符串字段，不遍历评论面板或祖先对象图。 */
    fun vod_json_candidates(audio: Any): List<String> = string_fields(audio).mapNotNull { field ->
        runCatching {
            field.isAccessible = true
            (field.get(audio) as? String)?.takeIf {
                it.length <= 512 * 1024 && it.trimStart().startsWith("{") && it.contains("\"video_list\"")
            }
        }.getOrNull()
    }.distinct()

    private fun string_fields(audio: Any): List<java.lang.reflect.Field> {
        val result = mutableListOf<java.lang.reflect.Field>()
        var type: Class<*>? = audio.javaClass
        var depth = 0
        while (type != null && type != Any::class.java && depth++ < 6) {
            result += type.declaredFields.take(64).filter {
                it.type == String::class.java && !Modifier.isStatic(it.modifiers)
            }
            type = type.superclass
        }
        return result
    }

    private fun has_vid_annotation(field: java.lang.reflect.Field): Boolean = runCatching {
        field.declaredAnnotations.any { annotation ->
            annotation.annotationClass.java.name == "com.google.gson.annotations.SerializedName" &&
                annotation.annotationClass.java.getMethod("value").invoke(annotation) == "vid"
        }
    }.getOrDefault(false)
}
