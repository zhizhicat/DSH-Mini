package app.dsh.mini.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import app.dsh.mini.R
import kotlin.math.max

private fun dp(ctx: Context, v: Float): Float = v * ctx.resources.displayMetrics.density

/**
 * 首页状态圆环：底环 + 状态弧。三种画法与 v113 的 Compose Canvas 版一致：
 * 安装中=弧随进度填充；启动中=旋转的 90° 弧；其余=整圈静态色环（未安装只有底环）。
 */
class StatusRingView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    /** Flow：只画进度弧本身，让它明暗呼吸——用于进度暂时不走但仍在干活的阶段；环上始终只有一段弧，不会和进度混淆 */
    enum class Mode { Empty, Progress, Flow, Spin, Full }

    var mode = Mode.Empty
        set(v) { field = v; updateSpin(); invalidate() }
    var progress = 0f
        set(v) { field = v; invalidate() }
    var ringColor = Color.GRAY
        set(v) { field = v; invalidate() }
    var trackColor = Color.LTGRAY
        set(v) { field = v; invalidate() }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val oval = RectF()
    private var spinAngle = 0f
    private var spinning = false
    private val spinner = object : Runnable {
        override fun run() {
            // 线性匀速：1100ms 转一整圈
            val now = System.currentTimeMillis()
            if (lastTick > 0) spinAngle = (spinAngle + 360f * (now - lastTick) / 1100f) % 360f
            lastTick = now
            invalidate()
            if (spinning) postOnAnimation(this)
        }
    }
    private var lastTick = 0L

    private fun updateSpin() {
        val want = mode == Mode.Spin || mode == Mode.Flow
        if (want == spinning) return
        spinning = want
        removeCallbacks(spinner)
        lastTick = 0L
        if (want) postOnAnimation(spinner)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(spinner)
    }

    override fun onDraw(c: Canvas) {
        val strokeW = dp(context, 10f)
        paint.strokeWidth = strokeW
        oval.set(strokeW / 2, strokeW / 2, width - strokeW / 2, height - strokeW / 2)
        paint.color = trackColor
        c.drawArc(oval, 0f, 360f, false, paint)
        when (mode) {
            Mode.Progress -> {
                paint.color = ringColor
                c.drawArc(oval, -90f, 360f * progress.coerceIn(0f, 1f), false, paint)
            }
            Mode.Flow -> {
                // 呼吸：1.4 秒一个周期，透明度在 110~255 之间来回
                val phase = (System.currentTimeMillis() % 1400L) / 1400f
                paint.color = ringColor
                paint.alpha = (182 + 73 * Math.sin(phase * 2 * Math.PI)).toInt().coerceIn(110, 255)
                c.drawArc(oval, -90f, 360f * progress.coerceIn(0f, 1f), false, paint)
                paint.alpha = 255
            }
            Mode.Spin -> {
                c.save()
                c.rotate(spinAngle, width / 2f, height / 2f)
                paint.color = ringColor
                c.drawArc(oval, -90f, 90f, false, paint)
                c.restore()
            }
            Mode.Full -> {
                paint.color = ringColor
                c.drawArc(oval, 0f, 360f, false, paint)
            }
            Mode.Empty -> {}
        }
    }
}

/**
 * 线条图标（房子 / 终端 / 滑杆 / 收起框 / 三条杠 / 左右箭头）：按 24 格坐标画，
 * 图形与 v113 Compose Canvas 版逐点一致，不依赖图标库。颜色由代码设置。
 */
class IconView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    enum class Kind { Home, Term, Tune, Hide, Burger, ArrowLeft, ArrowRight }

    var kind = Kind.ArrowRight
        set(v) { field = v; invalidate() }
    var color = Color.BLACK
        set(v) { field = v; invalidate() }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }

    override fun onDraw(c: Canvas) {
        val s = width / 24f
        paint.color = color
        paint.strokeWidth = dp(context, 2f)
        fun l(x1: Float, y1: Float, x2: Float, y2: Float) = c.drawLine(x1 * s, y1 * s, x2 * s, y2 * s, paint)
        val p = Path()
        when (kind) {
            Kind.Home -> {
                p.moveTo(3f * s, 10.5f * s); p.lineTo(12f * s, 3f * s); p.lineTo(21f * s, 10.5f * s)
                p.lineTo(21f * s, 21f * s); p.lineTo(3f * s, 21f * s); p.close()
                c.drawPath(p, paint)
            }
            Kind.Term -> {
                val r = RectF(3f * s, 4f * s, 21f * s, 20f * s)
                c.drawRoundRect(r, 2f * s, 2f * s, paint)
                p.moveTo(7f * s, 9f * s); p.lineTo(11f * s, 12f * s); p.lineTo(7f * s, 15f * s)
                c.drawPath(p, paint)
                l(13f, 15f, 17f, 15f)
            }
            Kind.Hide -> {
                val r = RectF(4f * s, 5.5f * s, 20f * s, 18.5f * s)
                c.drawRoundRect(r, 2.5f * s, 2.5f * s, paint)
                l(9f, 12f, 15f, 12f)
            }
            Kind.Tune -> {
                l(4f, 8f, 14f, 8f); l(18f, 8f, 20f, 8f)
                c.drawCircle(16f * s, 8f * s, 2f * s, paint)
                l(4f, 16f, 6f, 16f); l(10f, 16f, 20f, 16f)
                c.drawCircle(8f * s, 16f * s, 2f * s, paint)
            }
            // 三条杠按自身尺寸的 20% / 50% / 80% 高度画，线宽 1.8dp
            Kind.Burger -> {
                paint.strokeWidth = dp(context, 1.8f)
                val w = width.toFloat()
                c.drawLine(0f, w * 0.2f, w, w * 0.2f, paint)
                c.drawLine(0f, w * 0.5f, w, w * 0.5f, paint)
                c.drawLine(0f, w * 0.8f, w, w * 0.8f, paint)
            }
            Kind.ArrowLeft, Kind.ArrowRight -> {
                paint.strokeWidth = dp(context, 1.8f)
                val w = width.toFloat(); val h = height.toFloat()
                val left = kind == Kind.ArrowLeft
                val tipX = if (left) w * 0.3f else w * 0.7f
                val tailX = if (left) w * 0.7f else w * 0.3f
                p.moveTo(tailX, h * 0.15f); p.lineTo(tipX, h * 0.5f); p.lineTo(tailX, h * 0.85f)
                c.drawPath(p, paint)
            }
        }
    }
}

/** 自动换行的横向排列（源标签用）：子元素依次排，排不下就换到下一行，行内与行间各留 gap */
class FlowLayout @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : ViewGroup(ctx, attrs) {

    var gap = dp(ctx, 8f)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        var x = 0f; var y = 0f; var lineH = 0f
        for (i in 0 until childCount) {
            val ch = getChildAt(i)
            if (ch.visibility == GONE) continue
            measureChild(ch, widthMeasureSpec, heightMeasureSpec)
            val cw = ch.measuredWidth; val chh = ch.measuredHeight
            if (x > 0 && x + cw > w) { x = 0f; y += lineH + gap; lineH = 0f }
            x += cw + gap
            lineH = max(lineH, chh.toFloat())
        }
        setMeasuredDimension(w, resolveSize((y + lineH).toInt(), heightMeasureSpec))
    }

    @SuppressLint("DrawAllocation")
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        var x = 0f; var y = 0f; var lineH = 0f
        for (i in 0 until childCount) {
            val ch = getChildAt(i)
            if (ch.visibility == GONE) continue
            val cw = ch.measuredWidth; val chh = ch.measuredHeight
            if (x > 0 && x + cw > w) { x = 0f; y += lineH + gap; lineH = 0f }
            ch.layout(x.toInt(), y.toInt(), (x + cw).toInt(), (y + chh).toInt())
            x += cw + gap
            lineH = max(lineH, chh.toFloat())
        }
    }
}
