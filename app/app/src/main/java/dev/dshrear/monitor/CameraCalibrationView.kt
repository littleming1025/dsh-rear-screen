package dev.dshrear.monitor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/**
 * Calibration overlay for the rear panel's camera-lens cutouts.
 *
 * The Xiaomi 17 Pro Max rear display (976x596) reports its camera cutout to
 * Android as one big ~296px rectangle, which forces the dashboard to blank the
 * whole left strip. Physically only the two lens circles are non-displayable —
 * the pixels around them work fine. This view lets the user align two circles
 * onto the real lenses (drag the body to move, drag the amber handle to resize);
 * the saved positions tell the dashboard exactly which pixels to avoid, so every
 * other pixel can be used.
 *
 * Coordinates are display pixels; the view fills the 976x596 panel.
 */
class CameraCalibrationView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    /** [cx1, cy1, r1, cx2, cy2, r2] — top lens first, then bottom. */
    var circles: FloatArray = floatArrayOf(148f, 165f, 112f, 148f, 431f, 112f)
        set(value) {
            field = value
            invalidate()
        }

    private enum class Target { NONE, MOVE, RESIZE }
    private var active = -1
    private var target = Target.NONE
    private val dragOff = PointF()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x2E4D6BFE.toInt()
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        color = 0xFF4D6BFE.toInt()
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFFB020.toInt()
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 24f
        textAlign = Paint.Align.CENTER
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFCFD8DC.toInt()
        textSize = 19f
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()

    /** Bright-green frame on the four panel edges — a verification reference so the
     *  user can see whether rendered content truly reaches the physical edges. */
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 14f
        color = 0xFF00E676.toInt()
    }
    /** White crosshair at each circle's centre for precise lens alignment. */
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.WHITE
    }

    private fun handle(i: Int) = PointF(circles[i * 3] + circles[i * 3 + 2], circles[i * 3 + 1])

    /**
     * Nudge circle `i` by (dx, dy) pixels. The camera-cutout region (where the
     * lenses sit) cannot be touched and the edge-drag handles are too small to hit,
     * so the on-screen control buttons drive positioning through this instead.
     */
    fun nudge(i: Int, dx: Int, dy: Int) {
        val b = i * 3
        circles[b] = (circles[b] + dx).coerceIn(0f, width.toFloat())
        circles[b + 1] = (circles[b + 1] + dy).coerceIn(0f, height.toFloat())
        invalidate()
    }

    /** Grow (+) / shrink (−) circle `i`'s radius by `delta` pixels. */
    fun resize(i: Int, delta: Float) {
        val b = i * 3
        circles[b + 2] = (circles[b + 2] + delta).coerceIn(30f, 300f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // Panel boundary frame on all four edges: lets the user verify the content
        // truly reaches the physical panel edges (nothing clipped by the system's
        // safe area). Drawn first so the lens circles sit on top.
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRect(rect, framePaint)
        for (i in 0..1) {
            val b = i * 3
            val cx = circles[b]; val cy = circles[b + 1]; val r = circles[b + 2]
            rect.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawOval(rect, fillPaint)
            canvas.drawOval(rect, strokePaint)
            // Centre crosshair — align this onto the physical lens centre.
            canvas.drawLine(cx - 16f, cy, cx + 16f, cy, crossPaint)
            canvas.drawLine(cx, cy - 16f, cx, cy + 16f, crossPaint)
            val hp = handle(i)
            canvas.drawCircle(hp.x, hp.y, 13f, handlePaint)
            canvas.drawText(if (i == 0) "上镜头" else "下镜头", cx, (cy - r).coerceAtLeast(56f) - 12f, labelPaint)
        }
        canvas.drawText("绿框=背屏四边边界 · 右侧按钮移动/缩放，十字对准镜头", width / 2f, 36f, hintPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Resize handle wins over the body so an edge touch resizes.
                for (i in 0..1) {
                    val hp = handle(i)
                    if (hypot(event.x - hp.x, event.y - hp.y) < 44f) {
                        active = i; target = Target.RESIZE; return true
                    }
                }
                for (i in 0..1) {
                    val b = i * 3
                    if (hypot(event.x - circles[b], event.y - circles[b + 1]) <= circles[b + 2]) {
                        active = i; target = Target.MOVE
                        dragOff.set(event.x - circles[b], event.y - circles[b + 1])
                        return true
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (active < 0) return true
                val b = active * 3
                when (target) {
                    Target.MOVE -> {
                        circles[b] = (event.x - dragOff.x).coerceIn(0f, width.toFloat())
                        circles[b + 1] = (event.y - dragOff.y).coerceIn(0f, height.toFloat())
                    }
                    Target.RESIZE -> {
                        val d = hypot(event.x - circles[b], event.y - circles[b + 1])
                        circles[b + 2] = d.coerceIn(30f, 300f)
                    }
                    Target.NONE -> {}
                }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                active = -1; target = Target.NONE
            }
        }
        return true
    }
}
