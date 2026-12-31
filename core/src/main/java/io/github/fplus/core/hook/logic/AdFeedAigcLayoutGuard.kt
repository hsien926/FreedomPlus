// Kotlin · AdFeedAigcLayoutGuard.kt · Android / Xposed · AIGC 组件选择前布局判定
package io.github.fplus.core.hook.logic

/**
 * 判断 AIGC 提示条组件是否因当前布局不兼容而应跳过加载。
 *
 * 40.3.0 反编译：AdFeedAigcComponent.LJJII（onBind）依赖 R.id.oul / oog / g0w 等子 View，
 * 转发布局缺少这些节点时会抛 NPE；组件选择阶段若先确认布局缺失，可直接不加载该组件，
 * 保持 ViewHolder 与其它组件正常绑定。
 */
object AdFeedAigcLayoutGuard {
    const val CONTAINER_NAME = "w5"
    val REQUIRED_VIEW_NAMES: List<String> = listOf(
        "oul",
        "oog",
        "g0w",
        "5a2",
        "7f6",
        "44c",
    )

    data class LayoutProbe(
        val containerPresent: Boolean,
        val missingViews: List<String>,
    )

    /** probe 为 null 表示布局/资源未解析成功：fail-open，不跳过。 */
    fun shouldSkip(probe: LayoutProbe?): Boolean {
        if (probe == null) return false
        if (!probe.containerPresent) return true
        return probe.missingViews.isNotEmpty()
    }
}