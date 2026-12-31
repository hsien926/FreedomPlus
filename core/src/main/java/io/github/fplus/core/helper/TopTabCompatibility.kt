// Kotlin · TopTabCompatibility.kt · JVM 11 / Android 调用层 · 顶部容器结构识别
package io.github.fplus.core.helper

internal object TopTabCompatibility {
    const val modern_item = "com.ss.android.ugc.aweme.homepage.tab.top.ui.tabstrip.item.HomeTopTabItemViewNew"
    private val title_names = setOf(
        "com.ss.android.ugc.aweme.homepage.tab.top.ui.titlebar.MainTitleBar",
        "com.ss.android.ugc.aweme.homepage.ui.titlebar.MainTitleBar",
    )
    private val strip_names = setOf(
        "com.ss.android.ugc.aweme.homepage.tab.top.ui.tabstrip.scroll.MainTabStripScrollView",
        "com.ss.android.ugc.aweme.homepage.ui.view.MainTabStripScrollView",
    )

    data class Structure(val title: Boolean, val strip: Boolean, val container_fallback: Boolean)

    fun may_hide_label(clickable_ancestor_found: Boolean, ancestor_has_single_label: Boolean): Boolean =
        !clickable_ancestor_found || ancestor_has_single_label

    fun inspect(type: Class<*>, modern_item_available: Boolean): Structure =
        inspect_names(hierarchy(type).map { it.name }.toList(), modern_item_available)

    fun inspect_names(names: List<String>, modern_item_available: Boolean): Structure {
        val strip = names.any { it in strip_names }
        return Structure(names.any { it in title_names }, strip,
            strip && (!modern_item_available ||
                "com.ss.android.ugc.aweme.homepage.ui.view.MainTabStripScrollView" in names))
    }

    private fun hierarchy(type: Class<*>): Sequence<Class<*>> =
        generateSequence(type) { it.superclass }
}
