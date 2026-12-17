// Kotlin · EmojiSaveTasks.kt · JVM 11 · 原子任务准入和可重试状态
package io.github.fplus.core.hook.logic

/** 容量检查和去重属于同一个临界区，下载/编码/发布均不在此锁内运行。 */
internal class EmojiSaveTasks(private val capacity: Int) {
    enum class Admission { ACCEPTED, DUPLICATE, FULL }
    enum class Stage { DOWNLOAD, INSPECT, WAIT_ENCODE, ENCODE, VERIFY, PUBLISH }
    private val active = mutableMapOf<List<String>, Stage>()

    init { require(capacity > 0) }
    private fun key(urls: List<String>) = urls.distinct().sorted()

    @Synchronized fun admit(urls: List<String>): Admission {
        val key = key(urls)
        if (active.containsKey(key)) return Admission.DUPLICATE
        if (active.size >= capacity) return Admission.FULL
        active[key] = Stage.DOWNLOAD
        return Admission.ACCEPTED
    }

    @Synchronized fun stage(urls: List<String>, stage: Stage) {
        val key = key(urls)
        if (active.containsKey(key)) active[key] = stage
    }

    @Synchronized fun stage(urls: List<String>): Stage? = active[key(urls)]
    @Synchronized fun finish(urls: List<String>) { active.remove(key(urls)) }
}
