// Kotlin · EmojiSavePublication.kt · JVM 11 · 媒体发布事务
package io.github.fplus.core.hook.logic

/** 仅在写入、校验、提交均完成后返回；失败或取消均回滚本次资源。 */
internal object EmojiSavePublication {
    inline fun <T> publish(create: () -> T, write: (T) -> Unit, commit: (T) -> Unit, rollback: (T) -> Unit): T {
        val target = create()
        var committed = false
        try {
            write(target)
            commit(target)
            committed = true
            return target
        } finally {
            if (!committed) rollback(target)
        }
    }
}
