// Kotlin · ObserverBindingState.kt · JVM 11 · 窗口观察者绑定状态
package io.github.fplus.core.helper

/** 与 Android 无关；null 表示尚未 attach，取消是终态，重新绑定需创建新实例。 */
internal class ObserverBindingState<O : Any>(
    private val is_alive: (O) -> Boolean,
    private val register: (O) -> Unit,
    private val unregister: (O) -> Unit,
) {
    var is_active = true
        private set
    var observer: O? = null
        private set

    fun attach(current: O?) {
        if (!is_active) return
        if (current != null && observer === current && is_alive(current)) return
        detach()
        if (current == null || !is_alive(current)) return
        register(current)
        observer = current
    }

    fun detach() {
        val previous = observer ?: return
        observer = null
        if (is_alive(previous)) unregister(previous)
    }

    fun cancel() {
        is_active = false
        detach()
    }
}
