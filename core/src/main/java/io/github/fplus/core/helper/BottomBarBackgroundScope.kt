// Kotlin · BottomBarBackgroundScope.kt · JVM 11 / Android 7+ · 底栏背景处理范围
package io.github.fplus.core.helper

import java.util.Collections
import java.util.WeakHashMap

internal class BottomBarBackgroundScope<T : Any> {
    private val bar_roots = Collections.synchronizedMap(WeakHashMap<T, Boolean>())
    private val ancestor_surfaces = Collections.synchronizedMap(WeakHashMap<T, Boolean>())

    fun track_bar(view: T) {
        bar_roots[view] = true
    }

    fun track_ancestor(view: T) {
        ancestor_surfaces[view] = true
    }

    fun contains(view: T, parent_of: (T) -> T?): Boolean {
        // 祖先只清自身背景；把它当作底栏根会误清兄弟控件的背景。
        if (ancestor_surfaces.containsKey(view)) return true
        var node: T? = view
        repeat(12) {
            val current = node ?: return false
            if (bar_roots.containsKey(current)) return true
            node = parent_of(current)
        }
        return false
    }
}
