package io.github.fplus.core.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.Colors
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.Typography
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.accompanist.systemuicontroller.rememberSystemUiController

@Composable
fun ModuleTheme(
    isDark: Boolean = isSystemInDarkTheme(),
    followSystem: Boolean = true,
    content: @Composable () -> Unit,
) {
    val typography = autoTypography(isDark = if (followSystem) isSystemInDarkTheme() else isDark)
    val colors = autoColors(isDark = if (followSystem) isSystemInDarkTheme() else isDark)
    val darkIcons = !((if (followSystem) isSystemInDarkTheme() else isDark))

    MaterialTheme(
        typography = typography,
        colors = colors,
    ) {
        rememberSystemUiController().run {
            setSystemBarsColor(
                color = MaterialTheme.colors.background,
                darkIcons = darkIcons,
            )
        }

        Surface(
            modifier = Modifier.windowInsetsPadding(WindowInsets.systemBars),
            color = MaterialTheme.colors.background,
            contentColor = MaterialTheme.colors.background,
            content = content,
        )
    }
}

@Composable
private fun autoTypography(isDark: Boolean): Typography {
    // 排版令牌：标题层级 Medium 字重、正文 Regular，颜色取前景角色（COUI 排版习惯）
    val headline = Color(0xFFFFFFFF)
    val bodySoft = Color(0xFFE3E2E6)
    if (isDark) {
        return MaterialTheme.typography.copy(
            h1 = TextStyle(fontSize = 57.sp, fontWeight = FontWeight.Medium, color = headline),
            h2 = TextStyle(fontSize = 45.sp, fontWeight = FontWeight.Medium, color = headline),
            h3 = TextStyle(fontSize = 36.sp, fontWeight = FontWeight.Medium, color = headline),
            h4 = TextStyle(fontSize = 32.sp, fontWeight = FontWeight.Medium, color = headline),
            h5 = TextStyle(fontSize = 28.sp, fontWeight = FontWeight.Medium, color = headline),
            h6 = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.Medium, color = headline),
            subtitle1 = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Medium, color = headline),
            subtitle2 = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Normal, color = bodySoft),
            body1 = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium, color = headline),
            body2 = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Normal, color = bodySoft),
            button = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium, color = headline),
            caption = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Normal, color = bodySoft),
            overline = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Normal, color = bodySoft),
        )
    } else {
        val ink = Color(0xFF191919)
        val inkSoft = Color(0xFF474747)
        return MaterialTheme.typography.copy(
            h1 = TextStyle(fontSize = 57.sp, fontWeight = FontWeight.Medium, color = ink),
            h2 = TextStyle(fontSize = 45.sp, fontWeight = FontWeight.Medium, color = ink),
            h3 = TextStyle(fontSize = 36.sp, fontWeight = FontWeight.Medium, color = ink),
            h4 = TextStyle(fontSize = 32.sp, fontWeight = FontWeight.Medium, color = ink),
            h5 = TextStyle(fontSize = 28.sp, fontWeight = FontWeight.Medium, color = ink),
            h6 = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.Medium, color = ink),
            subtitle1 = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Medium, color = ink),
            subtitle2 = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Normal, color = inkSoft),
            body1 = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium, color = ink),
            body2 = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Normal, color = inkSoft),
            button = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium, color = ink),
            caption = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Normal, color = inkSoft),
            overline = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Normal, color = inkSoft),
        )
    }
}

/**
 * 颜色令牌（对齐 COUI-Kit 原生预设）：
 * 中性表面 + Theme.COUI 蓝色强调色（浅 #0080FF / 深 #3D8EFF），
 * 页面与表面色遵循 ColorOS 中性色板——浅色冷灰白底 + 白色表面，
 * 深色近黑底 + 深灰表面，文字取前景角色。
 */
@Composable
private fun autoColors(isDark: Boolean): Colors {
    return if (isDark) {
        MaterialTheme.colors.copy(
            primary = Color(0xFF3D8EFF),
            primaryVariant = Color(0xFF66A9FF),
            secondary = Color(0xFF3D8EFF),
            secondaryVariant = Color(0xFF66A9FF),
            background = Color(0xFF111214),
            surface = Color(0xFF1A1C20),
            error = Color(0xFFFF6B6B),
            onPrimary = Color(0xFFFFFFFF),
            onSecondary = Color(0xFFFFFFFF),
            onBackground = Color(0xFFFFFFFF),
            onSurface = Color(0xFFE3E2E6),
            onError = Color(0xFF111214),
            isLight = false,
        )
    } else {
        MaterialTheme.colors.copy(
            primary = Color(0xFF0080FF),
            primaryVariant = Color(0xFF339EFF),
            secondary = Color(0xFF0080FF),
            secondaryVariant = Color(0xFF339EFF),
            background = Color(0xFFF5F6F8),
            surface = Color(0xFFFFFFFF),
            error = Color(0xFFE5484D),
            onPrimary = Color(0xFFFFFFFF),
            onSecondary = Color(0xFFFFFFFF),
            onBackground = Color(0xFF191919),
            onSurface = Color(0xFF191919),
            onError = Color(0xFFFFFFFF),
            isLight = true,
        )
    }
}

val Dp.asSP: TextUnit get() = this.value.sp

val TextUnit.asDp: Dp get() = this.value.dp