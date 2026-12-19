package dev.dshrear.monitor

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Status animation drawn around the rear panel's camera lenses.
 *
 * The two lens rings meet in the middle and read as a figure-"8". The rings hug the
 * calibrated lens circles ([circles]); motion + colour encode the session state:
 *
 *  - [Mode.WORKING]: static blue rings + a thick blue light-dot that travels the
 *                    figure-8 (top ring clockwise, then bottom ring counter-clockwise,
 *                    flowing continuously through the shared crossing) with a soft
 *                    comet trail.
 *  - [Mode.NEEDS]:   amber rings breathing gently + a large amber glow-dot plugged at
 *                    the figure-8 crossing, throbbing to signal "blocked — action needed".
 *  - [Mode.DONE]:    slow calm green breathing (finished / idle)
 *  - [Mode.OFF]:     faint static rings (disconnected)
 *
 * Set [circles] to the user's calibrated lens circles ([cx1,cy1,r1,cx2,cy2,r2] in
 * view pixels) so the rings sit exactly around the lenses; when null it falls back to
 * a two-ring layout centred in the view.
 */
class StatusRingView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    enum class Mode { OFF, WORKING, NEEDS, DONE }

    var mode: Mode = Mode.OFF
        set(value) {
            if (field == value) {
                // Redundant set: don't restart (would reset the phase and stutter) — UNLESS the
                // animation died (e.g. cancelled in onDetachedFromWindow) and this mode needs
                // one; then revive it so a re-attached view is never left static.
                if (animator == null && durationFor(value) > 0L) applyAnim()
                return
            }
            val from = colorFor() // colour of the mode we are leaving
            field = value
            val to = colorFor() // colour of the mode we are entering
            startTransition(from, to)
            applyAnim()
        }

    /** Calibrated lens circles [cx1,cy1,r1,cx2,cy2,r2] in view pixels; rings hug each lens. */
    var circles: FloatArray? = null
        set(value) {
            field = value
            invalidate()
        }

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val glowShaderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()
    private var phase = 0f
    private var animator: ValueAnimator? = null

    // Mode-change transition: the ring colour morphs from the old state to the new one
    // while an expanding "ripple" ping announces the change, so state switches feel
    // like a smooth crossfade instead of a hard cut.
    private var transitionT = 1f // 1 = idle (no transition running)
    private var transitionFrom = 0
    private var transitionTo = 0
    private var transitionAnimator: ValueAnimator? = null

    // One-shot confirmation burst linked to the approve/reject buttons. It plays OVER the
    // current mode: the rings flash the burst colour and fire expanding ripple(s), so a tap
    // on 允许/提交 reads as a calm green "accepted" bloom, and 拒绝/不回答 as a tight red
    // double-buzz — distinct in colour, spread, pulse rhythm and duration.
    private var burstT = 1f // 1 = idle (no burst running)
    private var burstColor = 0
    private var burstPositive = true
    private var burstAnimator: ValueAnimator? = null

    // Button→ring causality pulse (buttonPulse) + button press ripple (emitButtonRipple):
    // the tapped button emits a ripple in its own colour; the figure-8 "catches" it with an
    // incoming ripple + hit flash, then announces the running state with a running-blue
    // ripple. Supersedes the old burst() for the approve/reject/submit buttons.
    private var pulseT = 1f // 1 = idle
    private var pulseAnimator: ValueAnimator? = null
    private var pulseColor = 0
    private val pulseRunningColor = 0xFF4D6BFE.toInt() // running / WORKING blue
    private var buttonRippleT = 1f
    private var buttonRippleAnimator: ValueAnimator? = null
    private var buttonRippleColor = 0
    private var buttonRippleCx = 0f
    private var buttonRippleCy = 0f

    private fun lerpColor(a: Int, b: Int, t: Float): Int {
        val ar = (a shr 16) and 0xFF; val ag = (a shr 8) and 0xFF; val ab = a and 0xFF
        val br = (b shr 16) and 0xFF; val bg = (b shr 8) and 0xFF; val bb = b and 0xFF
        val rr = (ar + (br - ar) * t).toInt().coerceIn(0, 255)
        val rg = (ag + (bg - ag) * t).toInt().coerceIn(0, 255)
        val rb = (ab + (bb - ab) * t).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (rr shl 16) or (rg shl 8) or rb
    }

    private fun startTransition(from: Int, to: Int) {
        transitionAnimator?.cancel()
        transitionFrom = from
        transitionTo = to
        transitionT = 0f
        transitionAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 450L
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener {
                transitionT = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    private fun colorFor(): Int = when (mode) {
        Mode.WORKING -> 0xFF4D6BFE.toInt() // DeepSeek blue
        Mode.NEEDS -> 0xFFFFB020.toInt()   // amber
        Mode.DONE -> 0xFF00B578.toInt()    // green
        Mode.OFF -> 0xFF546E7A.toInt()    // gray
    }

    private fun applyAnim() {
        animator?.cancel()
        animator = null
        val duration = durationFor(mode)
        if (duration == 0L) {
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            this.duration = duration
            repeatCount = ValueAnimator.INFINITE
            // Constant-speed travel for the WORKING dot: the default ease-in/out makes
            // it crawl at the waist (cycle ends) and race through the middle of each lap.
            if (mode == Mode.WORKING) interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /**
     * Fire the approve/reject confirmation burst (called from the button click handlers).
     * [positive] = true for 允许/提交 (green, wide calm bloom); false for 拒绝/不回答
     * (red, tight double-buzz). The burst overlays whatever mode is active — it does not
     * change [mode]; once it finishes the rings return to the normal state animation.
     */
    fun burst(positive: Boolean) {
        burstAnimator?.cancel()
        burstPositive = positive
        burstColor = if (positive) 0xFF00D98B.toInt() else 0xFFFF5C5C.toInt()
        burstT = 0f
        burstAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (positive) 750L else 600L
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener {
                burstT = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /**
     * Fire the button→ring causality pulse (called from the approve/reject/submit click
     * handlers, alongside the action). [buttonColor] is the tapped button's colour — the
     * incoming ripple + hit flash use it; the outgoing ripple is always running-blue.
     * ~620ms: incoming ripple contracts from outside onto the rings (button colour) → the
     * rings flash + thicken as it lands → a running-blue ripple expands outward. Overlaid
     * on the current mode; does not change [mode].
     */
    fun buttonPulse(buttonColor: Int) {
        pulseColor = buttonColor
        pulseT = 0f
        pulseAnimator?.cancel()
        pulseAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 620L
            addUpdateListener {
                pulseT = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /** Emit a one-shot expanding ripple at (cx, cy) in view coordinates, in [color] — the
     *  "button sends a ripple outward" press feedback. Call on ACTION_DOWN. */
    fun emitButtonRipple(cx: Float, cy: Float, color: Int) {
        buttonRippleCx = cx
        buttonRippleCy = cy
        buttonRippleColor = color
        buttonRippleT = 0f
        buttonRippleAnimator?.cancel()
        buttonRippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320L
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener {
                buttonRippleT = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        transitionAnimator?.cancel()
        transitionAnimator = null
        burstAnimator?.cancel()
        burstAnimator = null
        pulseAnimator?.cancel()
        pulseAnimator = null
        buttonRippleAnimator?.cancel()
        buttonRippleAnimator = null
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // The mode setter only restarts the animation when the mode CHANGES; if this view was
        // detached (animator cancelled) and re-attached with the same mode, revive it here so
        // the figure-8 never stays frozen after a rear-screen re-post.
        applyAnim()
    }

    private fun durationFor(m: Mode): Long = when (m) {
        Mode.WORKING -> 2800L  // one full figure-8 traversal of the light-dot
        Mode.NEEDS -> 1100L    // blocking-dot throb
        Mode.DONE -> 3000L     // calm halo bloom
        else -> 0L
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val t = transitionT
        var color = if (t < 1f) lerpColor(transitionFrom, transitionTo, t) else colorFor()
        // Burst tint: while an approve/reject burst is running, flash the whole figure-8
        // toward the burst colour. FAST ATTACK — spikes to (nearly) full burst colour within
        // ~100ms then decays — so the rings read as an immediate REACTION to the button tap
        // (cause → effect), not a slow independent bloom.
        if (burstT < 1f) {
            val flash = if (burstT < 0.14f) burstT / 0.14f else (1f - burstT) / 0.86f
            color = lerpColor(color, burstColor, flash.coerceIn(0f, 1f) * 0.95f)
        }
        // Button-pulse "hit": a triangular flash peaking exactly when the incoming ripple
        // lands (pulseT≈0.5) — the rings catch the button's ripple (瞬亮).
        val pulseHit = if (pulseT < 1f) {
            (1f - abs(pulseT - 0.5f) / 0.5f).coerceIn(0f, 1f)
        } else 0f
        if (pulseHit > 0f) color = lerpColor(color, pulseColor, pulseHit * 0.85f)
        // Ring geometry: hug the calibrated lens circles when available, else a fallback
        // echoing two stacked lenses centred in the view. Ring radius = lens radius + a
        // small margin so the glow sits just around the physical cutout.
        val c = circles
        val margin = 12f
        val ax: Float; val ay: Float; val ar: Float
        val bx: Float; val by: Float; val br: Float
        if (c != null && c.size >= 6) {
            ax = c[0]; ay = c[1]; ar = c[2] + margin
            bx = c[3]; by = c[4]; br = c[5] + margin
        } else {
            val cx = w / 2f
            ax = cx; ay = h * 0.30f; ar = h * 0.20f
            bx = cx; by = h * 0.72f; br = ar
        }
        var sw = (ar.coerceAtLeast(br) * 0.055f).coerceIn(2.5f, 8f)
        if (pulseHit > 0f) sw *= (1f + pulseHit * 0.4f) // rings thicken as the pulse lands (微加粗)

        // --- Rings (hug the two lenses; together they read as a figure-8) ---
        fun ring(cx: Float, cy: Float, r: Float) {
            ringPaint.strokeWidth = sw
            glowPaint.strokeWidth = sw * 2.0f
            rect.set(cx - r, cy - r, cx + r, cy + r)
            when (mode) {
                Mode.WORKING -> {
                    // Static blue ring + soft glow; the motion is the travelling dot below.
                    glowPaint.color = (color and 0x00FFFFFF) or 0x33000000
                    canvas.drawOval(rect, glowPaint)
                    ringPaint.color = color
                    canvas.drawOval(rect, ringPaint)
                }
                Mode.NEEDS -> {
                    val pulse = 0.55f + 0.45f * (0.5f + 0.5f * sin(phase * 2 * PI.toFloat()))
                    ringPaint.color = (color and 0x00FFFFFF) or ((pulse * 255).toInt() shl 24)
                    glowPaint.color = (color and 0x00FFFFFF) or ((pulse * 80).toInt() shl 24)
                    canvas.drawOval(rect, glowPaint)
                    canvas.drawOval(rect, ringPaint)
                }
                Mode.DONE -> {
                    // Calm steady green ring + soft glow; the motion is the slow halo bloom.
                    glowPaint.color = (color and 0x00FFFFFF) or 0x2E000000
                    canvas.drawOval(rect, glowPaint)
                    ringPaint.color = (color and 0x00FFFFFF) or (0xB8 shl 24)
                    canvas.drawOval(rect, ringPaint)
                }
                Mode.OFF -> {
                    ringPaint.color = (color and 0x00FFFFFF) or 0x55000000
                    canvas.drawOval(rect, ringPaint)
                }
            }
        }
        // "Poked" kick: while a burst runs the rings briefly swell outward (fast attack,
        // then settle) — a physical reaction to the tap, on top of the colour flash.
        val burstKick = if (burstT < 1f) {
            val k = if (burstT < 0.12f) burstT / 0.12f else (1f - burstT) / 0.88f
            k.coerceIn(0f, 1f) * 0.06f
        } else 0f
        ring(ax, ay, ar * (1f + burstKick))
        ring(bx, by, br * (1f + burstKick))

        // --- Mode-change ripple: an expanding, fading ring "ping" around both lenses
        //     that announces the state switch (only while the transition is running).
        //     Suppressed while a button burst or pulse is playing so the ripples don't collide. ---
        if (t < 1f && burstT >= 1f && pulseT >= 1f) {
            val ra = ((1f - t) * 150).toInt().coerceIn(0, 255)
            val grow = 1f + t * 0.45f
            glowPaint.strokeWidth = sw * 1.1f
            glowPaint.color = (transitionTo and 0x00FFFFFF) or (ra shl 24)
            rect.set(ax - ar * grow, ay - ar * grow, ax + ar * grow, ay + ar * grow)
            canvas.drawOval(rect, glowPaint)
            rect.set(bx - br * grow, by - br * grow, bx + br * grow, by + br * grow)
            canvas.drawOval(rect, glowPaint)
        }

        // --- Status dots / halos on the figure-8 ---
        when (mode) {
            Mode.WORKING -> drawTravelingDot(canvas, ax, ay, ar, bx, by, br, sw, color)
            Mode.NEEDS -> drawBlockingDot(canvas, ax, ay, ar, bx, by, br, sw, color)
            Mode.DONE -> drawDoneHalos(canvas, ax, ay, ar, bx, by, br, sw, color)
            else -> Unit
        }

        // --- Approve/reject confirmation burst, overlaid on top of everything. ---
        if (burstT < 1f) drawBurst(canvas, ax, ay, ar, bx, by, br, sw)

        // --- Button→ring causality pulse + button press ripple, overlaid on top. ---
        if (pulseT < 1f) drawPulse(canvas, ax, ay, ar, bx, by, br, sw)
        if (buttonRippleT < 1f) drawButtonRipple(canvas)
    }

    /**
     * The approve/reject confirmation burst. [positive] (允许/提交) blooms a wide green
     * ripple outward with a soft glow at the figure-8 waist — a calm "accepted". Otherwise
     * (拒绝/不回答) fires a tight red ripple as two quick "buzz" pulses — a sharp "denied".
     * Runs on top of the current mode; the ring colour flash itself is applied in onDraw.
     */
    private fun drawBurst(
        canvas: Canvas, ax: Float, ay: Float, ar: Float, bx: Float, by: Float, br: Float,
        sw: Float,
    ) {
        val t = burstT
        glowPaint.strokeWidth = sw * 1.3f
        if (burstPositive) {
            // 允许/提交: a fast ping ripples outward (ease-out — shoots out then settles) and
            // fades, plus a waist glow that spikes with the flash — an immediate, generous
            // "let through" reaction to the tap.
            val ease = 1f - (1f - t) * (1f - t)
            val grow = 1f + ease * 0.55f
            val alpha = ((1f - t) * 205).toInt().coerceIn(0, 255)
            glowPaint.color = (burstColor and 0x00FFFFFF) or (alpha shl 24)
            rect.set(ax - ar * grow, ay - ar * grow, ax + ar * grow, ay + ar * grow)
            canvas.drawOval(rect, glowPaint)
            rect.set(bx - br * grow, by - br * grow, bx + br * grow, by + br * grow)
            canvas.drawOval(rect, glowPaint)
            // Waist glow spikes with the fast-attack flash (same envelope as the ring tint).
            val flash = if (t < 0.14f) t / 0.14f else (1f - t) / 0.86f
            val wpt = waistPoint(ax, ay, ar, bx, by, br)
            val glowR = maxOf(ar, br) * (0.4f + 0.6f * flash)
            glowShaderPaint.shader = RadialGradient(
                wpt[0], wpt[1], glowR,
                intArrayOf(
                    (burstColor and 0x00FFFFFF) or ((flash.coerceIn(0f, 1f) * 120).toInt() shl 24),
                    (burstColor and 0x00FFFFFF) or 0x00000000,
                ),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP,
            )
            canvas.drawCircle(wpt[0], wpt[1], glowR, glowShaderPaint)
        } else {
            // 拒绝/不回答: a tight ripple fires as two quick pulses (buzz) — staccato "denied".
            // Ease-out expansion keeps the first buzz snappy so it reads as a reaction.
            val ease = 1f - (1f - t) * (1f - t)
            val grow = 1f + ease * 0.28f
            val blip = abs(sin(t * 2f * PI.toFloat())) // peaks at t=0.25 & 0.75, null at 0/0.5/1
            val alpha = ((1f - t) * blip * 230).toInt().coerceIn(0, 255)
            glowPaint.color = (burstColor and 0x00FFFFFF) or (alpha shl 24)
            rect.set(ax - ar * grow, ay - ar * grow, ax + ar * grow, ay + ar * grow)
            canvas.drawOval(rect, glowPaint)
            rect.set(bx - br * grow, by - br * grow, bx + br * grow, by + br * grow)
            canvas.drawOval(rect, glowPaint)
        }
    }

    /**
     * The button→ring causality pulse. Phase 1 (t 0→0.5): an incoming ripple in the button
     * colour contracts from OUTSIDE (1.7× the ring radius) onto the rings, brightening as
     * it lands — the reverse of the button's outward ripple, i.e. "the ring catches it".
     * Phase 2 (t 0.5→1): a running-blue ripple expands outward + fades — the ring announcing
     * the running state. The rings' own flash/thicken (the "hit") is applied in onDraw.
     */
    private fun drawPulse(
        canvas: Canvas, ax: Float, ay: Float, ar: Float, bx: Float, by: Float, br: Float,
        sw: Float,
    ) {
        val t = pulseT
        glowPaint.strokeWidth = sw * 1.25f
        if (t < 0.5f) {
            val p = t / 0.5f
            val ease = p * p // ease-in: accelerates into the landing
            val grow = 1.7f - 0.7f * ease // 1.7× → 1.0× (contracts onto the ring)
            val alpha = (ease * 215).toInt().coerceIn(0, 255)
            glowPaint.color = (pulseColor and 0x00FFFFFF) or (alpha shl 24)
            rect.set(ax - ar * grow, ay - ar * grow, ax + ar * grow, ay + ar * grow)
            canvas.drawOval(rect, glowPaint)
            rect.set(bx - br * grow, by - br * grow, bx + br * grow, by + br * grow)
            canvas.drawOval(rect, glowPaint)
        } else {
            val p = (t - 0.5f) / 0.5f
            val ease = 1f - (1f - p) * (1f - p) // ease-out
            val grow = 1f + ease * 0.55f
            val alpha = ((1f - p) * 205).toInt().coerceIn(0, 255)
            glowPaint.color = (pulseRunningColor and 0x00FFFFFF) or (alpha shl 24)
            rect.set(ax - ar * grow, ay - ar * grow, ax + ar * grow, ay + ar * grow)
            canvas.drawOval(rect, glowPaint)
            rect.set(bx - br * grow, by - br * grow, bx + br * grow, by + br * grow)
            canvas.drawOval(rect, glowPaint)
        }
    }

    /** The button press ripple: one ring expanding outward from the tapped button and fading
     *  — "the button sends a ripple", drawn in the button's colour. */
    private fun drawButtonRipple(canvas: Canvas) {
        val t = buttonRippleT
        val ease = 1f - (1f - t) * (1f - t) // ease-out: shoots out then settles
        val maxR = minOf(width, height) * 0.40f
        val r = maxR * (0.10f + 0.90f * ease)
        val alpha = ((1f - t) * 215).toInt().coerceIn(0, 255)
        glowPaint.strokeWidth = (2.5f + 4.5f * (1f - t)) * resources.displayMetrics.density
        glowPaint.color = (buttonRippleColor and 0x00FFFFFF) or (alpha shl 24)
        canvas.drawCircle(buttonRippleCx, buttonRippleCy, r, glowPaint)
    }

    /**
     * Point on the figure-8 path at parameter [t] (wraps into [0,1)). The first half
     * loops the top ring clockwise, the second half loops the bottom ring
     * counter-clockwise, so the dot flows continuously through the shared crossing —
     * a single-stroke "8" rather than two separately-chased circles.
     */
    private fun pathPoint(
        t: Float, ax: Float, ay: Float, ar: Float, bx: Float, by: Float, br: Float,
    ): FloatArray {
        val tt = t - floor(t)
        val half = PI.toFloat() / 2f
        return if (tt < 0.5f) {
            val ang = half + tt * 4f * PI.toFloat() // top ring, clockwise
            floatArrayOf(ax + ar * cos(ang), ay + ar * sin(ang))
        } else {
            val ang = -half - (tt - 0.5f) * 4f * PI.toFloat() // bottom ring, counter-clockwise
            floatArrayOf(bx + br * cos(ang), by + br * sin(ang))
        }
    }

    /** The figure-8 crossing (waist): on the line between the two lens centres, at the
     *  radical axis — i.e. where the two rings meet / overlap. */
    private fun waistPoint(
        ax: Float, ay: Float, ar: Float, bx: Float, by: Float, br: Float,
    ): FloatArray {
        val dx = bx - ax; val dy = by - ay
        val d = sqrt(dx * dx + dy * dy)
        if (d < 0.001f) return floatArrayOf(ax, ay)
        val a = ((d * d + ar * ar - br * br) / (2f * d)).coerceIn(0f, d)
        return floatArrayOf(ax + dx / d * a, ay + dy / d * a)
    }

    /** WORKING: a thick blue light-dot with a soft radial glow + comet trail, looping the 8. */
    private fun drawTravelingDot(
        canvas: Canvas, ax: Float, ay: Float, ar: Float, bx: Float, by: Float, br: Float,
        sw: Float, color: Int,
    ) {
        val coreR = sw * 1.05f
        val glowR = sw * 2.9f
        // Comet trail: a few fading, shrinking echoes behind the head.
        val trail = 5
        for (i in trail downTo 1) {
            val p = pathPoint(phase - i * 0.02f, ax, ay, ar, bx, by, br)
            val f = 1f - i.toFloat() / (trail + 1f)
            dotPaint.color = (color and 0x00FFFFFF) or ((150 * f).toInt() shl 24)
            canvas.drawCircle(p[0], p[1], coreR * (0.4f + 0.6f * f), dotPaint)
        }
        val p = pathPoint(phase, ax, ay, ar, bx, by, br)
        // Soft radial glow.
        glowShaderPaint.shader = RadialGradient(
            p[0], p[1], glowR,
            intArrayOf((color and 0x00FFFFFF) or (0xC0 shl 24), (color and 0x00FFFFFF) or 0x00000000),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(p[0], p[1], glowR, glowShaderPaint)
        // Coloured body + hot centre.
        dotPaint.color = color
        canvas.drawCircle(p[0], p[1], coreR, dotPaint)
        dotPaint.color = 0xFFDDE6FF.toInt()
        canvas.drawCircle(p[0], p[1], coreR * 0.5f, dotPaint)
    }

    /** NEEDS: a large amber glow-dot plugged at the figure-8 crossing, throbbing —
     *  reads as "the path is blocked, action is needed". */
    private fun drawBlockingDot(
        canvas: Canvas, ax: Float, ay: Float, ar: Float, bx: Float, by: Float, br: Float,
        sw: Float, color: Int,
    ) {
        val wpt = waistPoint(ax, ay, ar, bx, by, br)
        val pulse = 0.5f + 0.5f * sin(phase * 2 * PI.toFloat())
        val coreR = sw * (1.35f + 0.45f * pulse)
        val glowR = sw * (3.4f + 1.1f * pulse)
        glowShaderPaint.shader = RadialGradient(
            wpt[0], wpt[1], glowR,
            intArrayOf((color and 0x00FFFFFF) or (0xB8 shl 24), (color and 0x00FFFFFF) or 0x00000000),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(wpt[0], wpt[1], glowR, glowShaderPaint)
        dotPaint.color = (color and 0x00FFFFFF) or (((205 + 50 * pulse).toInt()).coerceIn(0, 255) shl 24)
        canvas.drawCircle(wpt[0], wpt[1], coreR, dotPaint)
        dotPaint.color = 0xFFFFE3A6.toInt()
        canvas.drawCircle(wpt[0], wpt[1], coreR * 0.5f, dotPaint)
    }

    /** DONE: a soft green halo that blooms outward from each ring and fades — a calm,
     *  repeating "completed" ping (distinct from WORKING's travel and NEEDS' throb). */
    private fun drawDoneHalos(
        canvas: Canvas, ax: Float, ay: Float, ar: Float, bx: Float, by: Float, br: Float,
        sw: Float, color: Int,
    ) {
        val grow = 1f + 0.30f * phase
        val alpha = ((1f - phase) * 110).toInt().coerceIn(0, 255)
        glowPaint.strokeWidth = sw * 1.5f
        glowPaint.color = (color and 0x00FFFFFF) or (alpha shl 24)
        rect.set(ax - ar * grow, ay - ar * grow, ax + ar * grow, ay + ar * grow)
        canvas.drawOval(rect, glowPaint)
        rect.set(bx - br * grow, by - br * grow, bx + br * grow, by + br * grow)
        canvas.drawOval(rect, glowPaint)
    }
}
