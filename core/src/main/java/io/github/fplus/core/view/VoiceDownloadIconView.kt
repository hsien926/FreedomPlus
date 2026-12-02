// Kotlin · VoiceDownloadIconView.kt · Android 7+ · 评论区语音下载小图标
package io.github.fplus.core.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/**
 * 语音消息气泡尾部的小型下载图标（纯自绘，不依赖宿主/模块资源）。
 *
 * 视觉：半透明圆底 + 白色向下箭头（托盘式下载符号），与抖音评论气泡的
 * 圆角风格保持一致；按下时圆底加深给出反馈。尺寸默认 24dp。
 */
class VoiceDownloadIconView(context: Context) : View(context) {
    companion object {
        /** 图标标记：复用时通过 viewTag 判断是否已注入，避免重复 addView */
        const val viewTag = "FreedomVoiceDownloadIcon"

        /** 图标与气泡内容的间距 */
        const val ICON_SIZE_DP = 24f
        const val ICON_MARGIN_DP = 4f
    }

    private val isDarkMode get() = (resources.configuration.uiMode and
        android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
        android.content.res.Configuration.UI_MODE_NIGHT_YES

    // 圆底与箭头颜色：深色模式浅一点，浅色模式深一点，保证两种主题都可读
    private val circleColor = if (isDarkMode) Color.parseColor("#33FFFFFF") else Color.parseColor("#22000000")
    private val pressedCircleColor = if (isDarkMode) Color.parseColor("#55FFFFFF") else Color.parseColor("#44000000")
    private val arrowColor = if (isDarkMode) Color.parseColor("#FFFFFFFF") else Color.parseColor("#FF606060")

    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val arrowPath = Path()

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

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        // 按压反馈：PRESSED 状态时圆底加深
        val nowPressed = isPressed
        if (nowPressed != pressed) {
            pressed = nowPressed
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val radius = dip2px(ICON_SIZE_DP) / 2f

        // 圆底
        circlePaint.color = if (pressed) pressedCircleColor else circleColor
        canvas.drawCircle(cx, cy, radius, circlePaint)

        // 向下箭头：竖线 + 两侧斜线（托盘式）
        val stroke = dip2px(1.8f).toFloat()
        arrowPaint.color = arrowColor
        arrowPaint.strokeWidth = stroke
        val unit = radius / 12f
        arrowPath.reset()
        // 竖杆
        arrowPath.moveTo(cx, cy - 6 * unit)
        arrowPath.lineTo(cx, cy + 4 * unit)
        // 底部斜线（箭头头部）
        arrowPath.moveTo(cx - 4 * unit, cy + 1 * unit)
        arrowPath.lineTo(cx, cy + 4.5f * unit)
        arrowPath.lineTo(cx + 4 * unit, cy + 1 * unit)
        // 托盘
        arrowPath.moveTo(cx - 6 * unit, cy + 7 * unit)
        arrowPath.lineTo(cx - 6 * unit, cy + 8 * unit)
        arrowPath.lineTo(cx + 6 * unit, cy + 8 * unit)
        arrowPath.lineTo(cx + 6 * unit, cy + 7 * unit)
        canvas.drawPath(arrowPath, arrowPaint)
    }

    private fun dip2px(value: Float): Int {
        return (value * resources.displayMetrics.density + 0.5f).toInt()
    }
}
