// Kotlin · EmojiSavePublicationTest.kt · JUnit 4 / JVM 11 · 事务可见性和失败回滚
package io.github.fplus.core.hook.logic

import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class EmojiSavePublicationTest {
    @Test fun returns_only_after_write_verify_and_commit_succeed() {
        val events = mutableListOf<String>()
        val row = EmojiSavePublication.publish(
            create = { events += "pending"; 7 },
            write = { events += "copy-sync-verify:$it" },
            commit = { events += "publish-index:$it" },
            rollback = { events += "delete:$it" },
        )
        assertEquals(7, row)
        assertEquals(listOf("pending", "copy-sync-verify:7", "publish-index:7"), events)
    }

    @Test fun copy_failure_never_publishes_and_removes_pending_row() {
        val events = mutableListOf<String>()
        try {
            EmojiSavePublication.publish(
                create = { 9 },
                write = { throw IOException("short read") },
                commit = { events += "publish" },
                rollback = { events += "delete:$it" },
            )
            fail("应传播写入失败")
        } catch (_: IOException) { }
        assertEquals(listOf("delete:9"), events)
    }

    @Test fun failed_index_confirmation_rolls_back_an_already_unhidden_row() {
        var exists = false
        var visible = false
        try {
            EmojiSavePublication.publish(
                create = { exists = true; 1 },
                write = { },
                commit = { visible = true; throw IOException("missing image index") },
                rollback = { exists = false; visible = false },
            )
            fail("索引未确认不能成功")
        } catch (_: IOException) { }
        assertFalse(exists)
        assertFalse(visible)
    }

    @Test fun cancellation_during_write_cleans_up_and_propagates_unchanged() {
        val cancelled = CancellationException("cancel")
        var rolled_back = false
        try {
            EmojiSavePublication.publish(
                create = { 1 },
                write = { throw cancelled },
                commit = { fail("取消后不能提交") },
                rollback = { rolled_back = true },
            )
            fail("应传播取消")
        } catch (error: CancellationException) { assertSame(cancelled, error) }
        assertTrue(rolled_back)
    }

    @Test fun create_failure_does_not_delete_an_unowned_row() {
        var rolled_back = false
        try {
            EmojiSavePublication.publish<Int>(
                create = { throw IOException("insert failed") },
                write = { }, commit = { }, rollback = { rolled_back = true },
            )
            fail("应传播创建失败")
        } catch (_: IOException) { }
        assertFalse(rolled_back)
    }
}
