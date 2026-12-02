package io.github.fplus.resource

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Shapes
import androidx.compose.ui.unit.dp

/**
 * 模块形状令牌（对齐 COUI-Kit 几何规范）：
 * ColorOS 组件体系以大圆角为特征——小控件 12dp、卡片 16dp、
 * 弹窗等浮层 20dp，整体圆角较 Material 默认明显增大。
 */
object ShapeRes {
    val defaultShapes = Shapes(
        small = RoundedCornerShape(12.dp),
        medium = RoundedCornerShape(16.dp),
        large = RoundedCornerShape(20.dp)
    )
}
