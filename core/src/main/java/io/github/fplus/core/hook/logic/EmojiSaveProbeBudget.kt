// Kotlin · EmojiSaveProbeBudget.kt · JVM 11 · 候选探测共享时限
package io.github.fplus.core.hook.logic

/** 使用单调时钟；静态候选不会因为还有更多 URL 而无限等待。 */
internal class EmojiSaveProbeBudget(
    private val total_ms: Long = 15_000,
    private val candidate_ms: Long = 10_000,
    private val now: () -> Long = System::nanoTime,
) {
    private val started = now()
    init { require(total_ms in 1..60_000 && candidate_ms in 1..total_ms) }

    fun next_timeout_ms(): Long {
        val remaining_ns = total_ms * 1_000_000 - (now() - started).coerceAtLeast(0)
        return minOf(candidate_ms, (remaining_ns / 1_000_000).coerceAtLeast(0))
    }
}
