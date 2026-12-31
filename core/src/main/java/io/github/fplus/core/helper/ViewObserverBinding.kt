// Kotlin · ViewObserverBinding.kt · Android 7+ / JVM 11 · View 本地窗口监听绑定
package io.github.fplus.core.helper

import android.view.View
import android.view.ViewTreeObserver

/** 绑定记录保存在 View 的 keyed tag 中；无全局强引用表。主线程调用。 */
internal class ViewObserverBinding private constructor(
    private val view: View,
    private val tag_id: Int,
    register: (ViewTreeObserver) -> Unit,
    unregister: (ViewTreeObserver) -> Unit,
) : View.OnAttachStateChangeListener {
    private val state = ObserverBindingState(
        is_alive = { observer: ViewTreeObserver -> observer.isAlive },
        register = register,
        unregister = { observer ->
            try {
                unregister(observer)
            } catch (error: IllegalStateException) {
                // 窗口销毁导致的 dead VTO 不再分发；其它 IllegalStateException 仍暴露。
                if (observer.isAlive) throw error
            }
        },
    )

    private fun refresh() {
        // 不读取未 attach View 的 floating VTO，避免 attach 时合并并使保存对象失效。
        state.attach(if (view.isAttachedToWindow) view.viewTreeObserver else null)
    }

    override fun onViewAttachedToWindow(v: View) = refresh()

    override fun onViewDetachedFromWindow(v: View) = state.detach()

    private fun cancel() {
        try {
            state.cancel()
        } finally {
            view.removeOnAttachStateChangeListener(this)
            if (view.getTag(tag_id) === this) view.setTag(tag_id, null)
        }
    }

    companion object {
        fun refresh(view: View, tag_id: Int): Boolean {
            val binding = view.getTag(tag_id) as? ViewObserverBinding ?: return false
            binding.refresh()
            return true
        }

        fun cancel(view: View?, tag_id: Int) {
            (view?.getTag(tag_id) as? ViewObserverBinding)?.cancel()
        }

        fun preDraw(view: View, tag_id: Int, callback: () -> Boolean) {
            if (refresh(view, tag_id)) return
            lateinit var binding: ViewObserverBinding
            val listener = ViewTreeObserver.OnPreDrawListener {
                if (binding.state.is_active && view.isAttachedToWindow) callback() else true
            }
            binding = ViewObserverBinding(view, tag_id,
                { it.addOnPreDrawListener(listener) },
                { it.removeOnPreDrawListener(listener) })
            install(binding)
        }

        fun globalLayout(view: View, tag_id: Int, callback: () -> Unit) {
            if (refresh(view, tag_id)) return
            lateinit var binding: ViewObserverBinding
            val listener = ViewTreeObserver.OnGlobalLayoutListener {
                if (binding.state.is_active && view.isAttachedToWindow) callback()
            }
            binding = ViewObserverBinding(view, tag_id,
                { it.addOnGlobalLayoutListener(listener) },
                { it.removeOnGlobalLayoutListener(listener) })
            install(binding)
        }

        private fun install(binding: ViewObserverBinding) {
            binding.view.setTag(binding.tag_id, binding)
            binding.view.addOnAttachStateChangeListener(binding)
            try {
                binding.refresh()
            } catch (error: RuntimeException) {
                binding.cancel()
                throw error
            }
        }
    }
}
