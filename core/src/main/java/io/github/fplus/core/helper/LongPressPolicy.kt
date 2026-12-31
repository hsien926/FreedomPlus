// Kotlin · LongPressPolicy.kt · JVM 11 / Android API 24 · 视频长按上下半屏策略与动作枚举
package io.github.fplus.core.helper

enum class LongPressAction(val code: Int, val label: String) {
    DISABLED(0, "禁用"),
    PLUGIN_MENU(1, "插件菜单面板"),
    MODULE_SETTING(2, "打开模块设置"),
    NATIVE_MENU(3, "抖音原生菜单");

    companion object {
        fun fromCode(code: Int, fallback: LongPressAction): LongPressAction {
            return values().firstOrNull { it.code == code } ?: fallback
        }
    }
}

object LongPressPolicy {
    data class LegacyConfig(
        val isLongPressSetting: Boolean,
        val isNeatMode: Boolean,
        val longPressMode: Boolean,
    )

    data class MigratedConfig(
        val enabled: Boolean,
        val topAction: LongPressAction,
        val bottomAction: LongPressAction,
    )

    const val DEFAULT_ENABLED = true
    val DEFAULT_TOP_ACTION = LongPressAction.PLUGIN_MENU
    val DEFAULT_BOTTOM_ACTION = LongPressAction.NATIVE_MENU

    /**
     * 将 PR19 之前的三个长按开关折算为上下半屏动作。
     * 返回 null 表示没有旧配置，或新配置已经存在，调用方应保留新配置。
     */
    fun migrateLegacyConfig(
        legacy: LegacyConfig?,
        hasAnyNewConfig: Boolean,
    ): MigratedConfig? {
        if (legacy == null || hasAnyNewConfig) return null

        return when {
            legacy.isLongPressSetting && !legacy.isNeatMode ->
                MigratedConfig(true, LongPressAction.MODULE_SETTING, LongPressAction.NATIVE_MENU)
            legacy.isLongPressSetting ->
                MigratedConfig(true, LongPressAction.MODULE_SETTING, LongPressAction.PLUGIN_MENU)
            !legacy.isNeatMode ->
                MigratedConfig(false, LongPressAction.NATIVE_MENU, LongPressAction.NATIVE_MENU)
            legacy.longPressMode ->
                MigratedConfig(true, LongPressAction.PLUGIN_MENU, LongPressAction.NATIVE_MENU)
            else ->
                MigratedConfig(true, LongPressAction.NATIVE_MENU, LongPressAction.PLUGIN_MENU)
        }
    }

    fun isInEdgeZone(x: Float, width: Int): Boolean {
        if (width <= 0) return false
        val edge = width / 8f
        return x < edge || x > width - edge
    }

    fun isTopHalf(y: Float, height: Int): Boolean {
        return y < height / 2f
    }

    /**
     * 计算一次视频长按应执行的动作。
     * 总开关关闭、屏幕尺寸无效或位于左右 1/8 快进边缘区时，一律放行抖音原生行为。
     */
    fun resolveAction(
        enabled: Boolean,
        topAction: LongPressAction,
        bottomAction: LongPressAction,
        x: Float,
        y: Float,
        width: Int,
        height: Int,
    ): LongPressAction {
        if (!enabled || width <= 0 || height <= 0) return LongPressAction.NATIVE_MENU
        if (isInEdgeZone(x, width)) return LongPressAction.NATIVE_MENU
        return if (isTopHalf(y, height)) topAction else bottomAction
    }

    fun shouldBlockNative(action: LongPressAction): Boolean {
        return action != LongPressAction.NATIVE_MENU
    }

    fun shouldTriggerPlugin(action: LongPressAction): Boolean {
        return action == LongPressAction.PLUGIN_MENU || action == LongPressAction.MODULE_SETTING
    }

    fun summary(
        enabled: Boolean,
        topAction: LongPressAction,
        bottomAction: LongPressAction,
    ): String {
        if (!enabled) return "已关闭（全屏保留抖音原生菜单），点击配置"
        return "上半：${topAction.label} / 下半：${bottomAction.label}（点击自定义）"
    }
}
