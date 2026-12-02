// Kotlin · VoiceDownloadIconView.kt · Android 7+ · 评论区语音下载小图标（COUI 凝光视效风格）
package io.github.fplus.core.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator

/**
 * 语音消息气泡尾部的小型下载图标（纯自绘，不依赖宿主/模块资源）。
 *
 * 视觉规范对齐 COUI-Kit（ColorOS 17「凝光视效」）设计语言：
 * - **材质底**：中性玻璃圆底——浅色模式淡黑玻璃、深色模式淡白玻璃
 *   （取 COUI 深色预设卡片同款 `0x1AFFFFFF` 透明度）；
 * - **轮廓光**：圆底内缘约 1px 白色轮廓光，自顶部向下渐隐
 *   （对应 COUI-Kit `CouiContour`「独立白光轮廓」效果）；
 * - **字形**：Lucide `download` 图标网格（24 栅格、描边宽 2、圆头圆角连接），
 *   单色图标遵循 COUI 图标规范——日间黑色 / 夜间白色，约 90% 不透明度；
 * - **按压反馈**：COUI 状态按压蒙层（圆底加深）+ 按压回弹动效
 *   （按下弹性缩小、松开带过冲回弹，仅作用于绘制变换不影响布局）。
 *
 * 尺寸默认 24dp；对外 API（[viewTag] / [ICON_SIZE_DP] / [ICON_MARGIN_DP]）保持不变。
 */
class VoiceDownloadIconView(context: Context) : View(context) {
    companion object {
        /** 图标标记：复用时通过 viewTag 判断是否已注入，避免重复 addView */
        const val viewTag = "FreedomVoiceDownloadIcon"

        /** 图标与气泡内容的间距 */
        const val ICON_SIZE_DP = 24f
        const val ICON_MARGIN_DP = 4f

        // —— COUI 凝光视效视觉参数（仅影响绘制，不参与布局测量） —— //

        /** 字形相对 24 栅格的缩放：保证托盘圆角不越出材质圆底 */
        private const val GLYPH_SCALE = 0.92f

        /** 按压缩放比例：COUI 按压回弹动效的最小态 */
        private const val PRESS_SCALE = 0.88f

        /** 按下 / 松开动效时长（ms）：按下短促响应，松开弹簧恢复 */
        private const val PRESS_IN_DURATION = 100L
        private const val PRESS_OUT_DURATION = 220L

        /** 松开回弹的过冲张力：模拟 ColorOS 按压回弹的弹簧手感 */
        private const val PRESS_OUT_BOUNCE = 1.8f
    }

    private val isDarkMode get() = (resources.configuration.uiMode and
        android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES

    // —— COUI 颜色令牌（CouiColor 语义角色：中性玻璃表面 + 日间黑 / 夜间白单色图标） —— //

    /** 材质底：中性玻璃圆底；深色模式取 COUI 深色预设卡片同款 10% 白 */
    private val materialColor = if (isDarkMode) Color.parseColor("#1AFFFFFF") else Color.parseColor("#14000000")

    /** 按压蒙层：COUI 状态反馈——按压时圆底加深（深色模式提亮） */
    private val materialPressedColor = if (isDarkMode) Color.parseColor("#2EFFFFFF") else Color.parseColor("#24000000")

    /** 字形：COUI 单色图标规范（约 90% 不透明度，日间黑 / 夜间白） */
    private val glyphColor = if (isDarkMode) Color.parseColor("#E6FFFFFF") else Color.parseColor("#E6000000")

    /** 轮廓光顶部亮度：深色模式白光更含蓄，避免暗底上过曝 */
    private val contourTopColor = if (isDarkMode) Color.parseColor("#66FFFFFF") else Color.parseColor("#B8FFFFFF")

    private val materialPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    /** 轮廓光画笔：内缘白色描边，颜色由顶部向下渐隐的渐变 shader 驱动 */
    private val contourPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glyphPath = Path()

    /** 轮廓光渐变 shader：依赖实际视图尺寸，在尺寸变化时构建 */
    private var contourShader: Shader? = null

    private var pressed = false

    init {
        // 供复用判断与事件拦截使用
        tag = viewTag
        // 必须显式分配 id：宿主的评论单元格是 ConstraintLayout，
        // ConstraintSet.clone 要求所有子 View 带 id，否则直接抛
        // RuntimeException 崩溃评论区。即使注入容器随后变化也不会再触发。
        id = generateViewId()
        // 扩大触摸热区：父容器会按下式 padding 计算最终占位
        val pad = dip2px(6f)
        setPadding(pad, pad, pad, pad)
        contentDescription = "下载语音"
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // padding 之外再留 ICON_SIZE_DP 的绘制区
        val size = dip2px(ICON_SIZE_DP) + paddingLeft + paddingRight
        setMeasuredDimension(size, size)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        buildContourShader()
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        // 按压反馈：COUI 按压蒙层（圆底加深）+ 按压回弹动效（缩放）
        val nowPressed = isPressed
        if (nowPressed != pressed) {
            pressed = nowPressed
            invalidate()
            animatePress(nowPressed)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val radius = dip2px(ICON_SIZE_DP) / 2f

        // 材质底：中性玻璃圆底（按压时叠加 COUI 按压蒙层）
        materialPaint.color = if (pressed) materialPressedColor else materialColor
        canvas.drawCircle(cx, cy, radius, materialPaint)

        // 轮廓光：内缘白色描边自顶向下渐隐（凝光视效的标志性光边）
        if (contourShader == null) buildContourShader()
        val contourRadius = radius - contourPaint.strokeWidth / 2f
        canvas.drawCircle(cx, cy, contourRadius, contourPaint)

        // 字形：Lucide download（托盘 + 箭头 + 竖杆）
        drawGlyph(canvas, cx, cy, radius)
    }

    /**
     * 构建轮廓光渐变：白色自圆底顶部最强、向下渐隐至透明，
     * 形成 ColorOS 17「凝光」材质的顶部受光边缘。
     */
    private fun buildContourShader() {
        if (height <= 0) return
        val stroke = contourStrokeWidth()
        val inset = stroke / 2f
        contourShader = LinearGradient(
            0f, inset, 0f, height - inset,
            contourTopColor, Color.TRANSPARENT,
            Shader.TileMode.CLAMP,
        )
        contourPaint.shader = contourShader
        contourPaint.strokeWidth = stroke
    }

    /** 轮廓光描边宽度：约 1px 发丝线（随屏幕密度缩放） */
    private fun contourStrokeWidth(): Float =
        maxOf(1f, resources.displayMetrics.density * 0.75f)

    /**
     * 绘制 Lucide `download` 字形（24 栅格坐标映射到圆底内区）：
     * 顶部竖杆（12,3 → 12,15）+ 箭头（7,10 → 12,15 → 17,10）
     * + 底部 2 栅格圆角的开口托盘（21,15 / 3,15 → 底边 y=19）。
     * 描边宽 2 栅格，圆头圆角连接，符合 COUI 图标几何规范。
     */
    private fun drawGlyph(canvas: Canvas, cx: Float, cy: Float, radius: Float) {
        val unit = radius / 12f * GLYPH_SCALE
        fun gx(grid: Float) = cx + (grid - 12f) * unit
        fun gy(grid: Float) = cy + (grid - 12f) * unit

        glyphPaint.color = glyphColor
        glyphPaint.strokeWidth = 2f * unit
        glyphPath.reset()

        // 竖杆：12,15 → 12,3
        glyphPath.moveTo(gx(12f), gy(15f))
        glyphPath.lineTo(gx(12f), gy(3f))
        // 箭头头部：7,10 → 12,15 → 17,10
        glyphPath.moveTo(gx(7f), gy(10f))
        glyphPath.lineTo(gx(12f), gy(15f))
        glyphPath.lineTo(gx(17f), gy(10f))
        // 托盘（开口朝上、底部圆角）：右竖线 → 右下圆角 → 底边 → 左下圆角 → 左竖线
        glyphPath.moveTo(gx(21f), gy(15f))
        glyphPath.lineTo(gx(21f), gy(17f))
        glyphPath.quadTo(gx(21f), gy(19f), gx(19f), gy(19f))
        glyphPath.lineTo(gx(5f), gy(19f))
        glyphPath.quadTo(gx(3f), gy(19f), gx(3f), gy(17f))
        glyphPath.lineTo(gx(3f), gy(15f))
        canvas.drawPath(glyphPath, glyphPaint)
    }

    /**
     * COUI 按压回弹动效：按下弹性缩小至 [PRESS_SCALE]，松开带过冲回弹恢复。
     * 仅作用于自身绘制变换（scaleX/scaleY），不改变布局占位，
     * 因此不影响 HCommentAudio 的右缘对齐与补扫逻辑。
     */
    private fun animatePress(toPressed: Boolean) {
        animate()
            .scaleX(if (toPressed) PRESS_SCALE else 1f)
            .scaleY(if (toPressed) PRESS_SCALE else 1f)
            .setDuration(if (toPressed) PRESS_IN_DURATION else PRESS_OUT_DURATION)
            .setInterpolator(
                if (toPressed) DecelerateInterpolator() else OvershootInterpolator(PRESS_OUT_BOUNCE)
            )
            .start()
    }

    private fun dip2px(value: Float): Int {
        return (value * resources.displayMetrics.density + 0.5f).toInt()
    }
}
