package io.github.fplus.resource

import androidx.compose.material.Colors
import androidx.compose.material.darkColors
import androidx.compose.material.lightColors
import androidx.compose.ui.graphics.Color

/**
 * 模块颜色令牌（对齐 COUI-Kit 原生预设设计语言）：
 *
 * - **中性表面**：浅色模式冷灰白背景 + 白色卡片，深色模式近黑背景 + 深灰卡片
 *   （深色卡片透明度取 COUI 深色预设同款 `0x1AFFFFFF` 白色叠加）；
 * - **文字色阶**：遵循 COUI 色盘令牌——日间主文字 `DARK_GRAY #191919`、
 *   次要文字 `GRAY #474747`、夜间反转；标题黑 / 正文灰 / 弱化项透明度递减；
 * - **强调色**：`Theme.COUI` 蓝色（`#0080FF` / 夜间 `#3D8EFF`），
 *   用于控件开启态与强调操作，不读取壁纸动态色。
 */
object ColorRes {
    val transparent = Color(0x00000000)

    /** COUI 强调蓝：浅色模式 */
    private val accentLight = Color(0xFF0080FF)

    /** COUI 强调蓝：深色模式（亮度提升以保证暗底可读） */
    private val accentDark = Color(0xFF3D8EFF)

    /** COUI 中性文字令牌：DARK_GRAY（日间主文字） */
    private val textDarkGray = Color(0xFF191919)

    /** COUI 中性文字令牌：GRAY（日间次要文字） */
    private val textGray = Color(0xFF474747)

    fun light() = KColors(
        // 文字：COUI 色阶——标题 DARK_GRAY、正文/次要 GRAY、弱化项 GRAY 60% 透明度
        title = textDarkGray,
        subtitle = textGray,
        body = textGray,
        caption = Color(0x99474747),
        // 分隔线：中性 8% 黑（凝光轮廓同款低对比细线）
        divider = Color(0x14000000),
        icon = textGray,
        // 控件开启态：COUI 蓝（拇指实色 / 轨道 30% 蓝罩）
        checkedThumb = accentLight,
        checkedTrack = Color(0x4D0080FF),
        // 控件关闭态：白拇指 + 12% 黑轨道
        uncheckedThumb = Color(0xFFFDFDFD),
        uncheckedTrack = Color(0x1F191919),
        colors = lightColors(
            primary = accentLight,
            primaryVariant = Color(0xFF339EFF),
            secondary = accentLight,
            secondaryVariant = Color(0xFF339EFF),
            // 中性表面：冷灰白页面底 + 白色组件表面
            background = Color(0xFFF5F6F8),
            surface = Color(0xFFFFFFFF),
            error = Color(0xFFE5484D),
            onPrimary = Color(0xFFFFFFFF),
            onSecondary = Color(0xFFFFFFFF),
            onBackground = textDarkGray,
            onSurface = textDarkGray,
            onError = Color(0xFFFFFFFF),
        )
    )

    fun dark() = KColors(
        // 文字：夜间反转——标题白、正文白 70%、弱化项白 50%
        title = Color(0xFFFFFFFF),
        subtitle = Color(0xB3FFFFFF),
        body = Color(0xB3FFFFFF),
        caption = Color(0x80FFFFFF),
        // 分隔线：白 10%（COUI 深色预设卡片同款透明度）
        divider = Color(0x1AFFFFFF),
        icon = Color(0xFFFFFFFF),
        // 控件开启态：夜间 COUI 蓝
        checkedThumb = accentDark,
        checkedTrack = Color(0x4D3D8EFF),
        // 控件关闭态：白 40% 拇指 + 白 12% 轨道
        uncheckedThumb = Color(0x66FFFFFF),
        uncheckedTrack = Color(0x1FFFFFFF),
        colors = darkColors(
            primary = accentDark,
            primaryVariant = Color(0xFF66A9FF),
            secondary = accentDark,
            secondaryVariant = Color(0xFF66A9FF),
            // 中性表面：近黑页面底 + 深灰组件表面（COUI 深色中性表面）
            background = Color(0xFF111214),
            surface = Color(0xFF1A1C20),
            error = Color(0xFFFF6B6B),
            onPrimary = Color(0xFFFFFFFF),
            onSecondary = Color(0xFFFFFFFF),
            onBackground = Color(0xFFFFFFFF),
            onSurface = Color(0xFFFFFFFF),
            onError = Color(0xFF111214),
        )
    )

    class KColors(
        val title: Color,
        val subtitle: Color,
        val body: Color,
        val caption: Color,
        val divider: Color,
        val icon: Color,
        val checkedThumb: Color,
        val checkedTrack: Color,
        val uncheckedThumb: Color,
        val uncheckedTrack: Color,
        val colors: Colors,
    )
}
