// Kotlin · EmojiSaveProbeBudgetTest.kt · JUnit 4 / JVM 11 · 有界候选探测
package io.github.fplus.core.hook.logic

import org.junit.Assert.*
import org.junit.Test

class EmojiSaveProbeBudgetTest {
    @Test fun each_candidate_is_capped_and_later_candidates_share_the_remaining_budget() {
        var clock = 900_000_000L
        val budget = EmojiSaveProbeBudget(now = { clock })
        assertEquals(10_000L, budget.next_timeout_ms())
        clock += 9_000_000_000L
        assertEquals(6_000L, budget.next_timeout_ms())
        clock += 5_500_000_000L
        assertEquals(500L, budget.next_timeout_ms())
        clock += 500_000_000L
        assertEquals(0L, budget.next_timeout_ms())
    }

    @Test fun inspection_time_counts_toward_the_same_deadline_and_never_restarts_it() {
        var clock = 0L
        val budget = EmojiSaveProbeBudget(now = { clock })
        clock = 16_000_000_000L
        assertEquals(0L, budget.next_timeout_ms())
        clock += 1_000_000_000L
        assertEquals(0L, budget.next_timeout_ms())
    }
}
