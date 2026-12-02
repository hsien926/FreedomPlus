package io.github.fplus.core.ui.component

import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Card
import androidx.compose.material.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * COUI 凝光卡片：
 * - 实色表面底（浅色白 / 深色深灰，取 `MaterialTheme.colors.surface`），
 *   在页面底色上呈现 ColorOS 分组卡片观感；
 * - 轮廓：默认 1dp 低对比描边，颜色未显式指定时解析为前景色 8% 透明度
 *   （凝光视效轮廓光的平面化表达，浅色黑罩 / 深色白罩自动适配）；
 * - 几何：默认 16dp 圆角（COUI 卡片规格）。
 *
 * 边框参数仍可通过 [FCardBorder] 显式覆盖，对外 API 保持兼容。
 */
@Composable
fun FCard(
    modifier: Modifier = Modifier,
    border: FCardBorder = FCardBorder(),
    content: @Composable () -> Unit,
) {
    // 边框色缺省时跟随主题：前景色 8% 透明度的中性轮廓线
    val borderColor = if (border.borderColor == Color.Unspecified) {
        MaterialTheme.colors.onSurface.copy(alpha = 0.08f)
    } else {
        border.borderColor
    }
    Card(
        modifier = modifier.border(
            width = border.borderWidth,
            color = borderColor,
            shape = border.borderShape,
        ),
        elevation = 0.dp,
        backgroundColor = MaterialTheme.colors.surface,
        shape = border.borderShape,
        content = content
    )
}

data class FCardBorder(
    var borderWidth: Dp = 1.dp,
    // Unspecified 表示跟随主题（onSurface 8%）；显式传色时优先
    var borderColor: Color = Color.Unspecified,
    var borderShape: Shape = RoundedCornerShape(16.dp),
)
