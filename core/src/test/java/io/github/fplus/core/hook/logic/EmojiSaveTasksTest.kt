// Kotlin · EmojiSaveTasksTest.kt · JUnit 4 / JVM 11 · 并发准入与重试
package io.github.fplus.core.hook.logic

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class EmojiSaveTasksTest {
    @Test fun duplicate_candidates_in_different_order_share_one_active_task() {
        val tasks = EmojiSaveTasks(2)
        assertEquals(EmojiSaveTasks.Admission.ACCEPTED, tasks.admit(listOf("a", "b", "a")))
        tasks.stage(listOf("b", "a"), EmojiSaveTasks.Stage.WAIT_ENCODE)
        assertEquals(EmojiSaveTasks.Admission.DUPLICATE, tasks.admit(listOf("b", "a")))
        assertEquals(EmojiSaveTasks.Stage.WAIT_ENCODE, tasks.stage(listOf("a", "b")))
    }

    @Test fun encoding_wait_does_not_block_an_unrelated_download_and_retry() {
        val tasks = EmojiSaveTasks(2)
        val slow = listOf("slow-heif")
        val fast = listOf("native-gif")
        tasks.admit(slow)
        tasks.stage(slow, EmojiSaveTasks.Stage.WAIT_ENCODE)
        assertEquals(EmojiSaveTasks.Admission.ACCEPTED, tasks.admit(fast))
        tasks.stage(fast, EmojiSaveTasks.Stage.PUBLISH)
        tasks.finish(fast)
        assertNull(tasks.stage(fast))
        assertEquals(EmojiSaveTasks.Admission.ACCEPTED, tasks.admit(fast))
        assertEquals(EmojiSaveTasks.Stage.WAIT_ENCODE, tasks.stage(slow))
    }

    @Test fun failure_or_cancellation_release_capacity_for_the_same_source() {
        val tasks = EmojiSaveTasks(1)
        val source = listOf("retry")
        tasks.admit(source)
        assertEquals(EmojiSaveTasks.Admission.FULL, tasks.admit(listOf("other")))
        assertEquals(EmojiSaveTasks.Admission.DUPLICATE, tasks.admit(source))
        tasks.finish(source)
        tasks.finish(source)
        assertEquals(EmojiSaveTasks.Admission.ACCEPTED, tasks.admit(source))
    }

    @Test fun simultaneous_admissions_cannot_exceed_capacity() {
        val tasks = EmojiSaveTasks(4)
        val pool = Executors.newFixedThreadPool(16)
        val ready = CountDownLatch(16)
        val start = CountDownLatch(1)
        try {
            val results = (0 until 16).map { index -> pool.submit<EmojiSaveTasks.Admission> {
                ready.countDown()
                check(start.await(5, TimeUnit.SECONDS))
                tasks.admit(listOf("source-$index"))
            } }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            val admissions = results.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(4, admissions.count { it == EmojiSaveTasks.Admission.ACCEPTED })
            assertEquals(12, admissions.count { it == EmojiSaveTasks.Admission.FULL })
        } finally {
            start.countDown()
            pool.shutdownNow()
        }
    }
}
