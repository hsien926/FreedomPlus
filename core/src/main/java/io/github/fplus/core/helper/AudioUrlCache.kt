// Kotlin · AudioUrlCache.kt · JVM 11 / Android 7+ · 仅缓存有精确 VOD 身份的语音直链
package io.github.fplus.core.helper

object AudioUrlCache {
    private const val MAX_SIZE = 64

    private val sources = object : LinkedHashMap<String, VoiceMediaSource>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VoiceMediaSource>): Boolean = size > MAX_SIZE
    }

    @Synchronized
    fun put(source: VoiceMediaSource) {
        sources[source.vid] = source
    }

    @Synchronized
    fun get(vid: String): VoiceMediaSource? = sources[vid]

    @Synchronized
    internal fun clear() = sources.clear()
}
