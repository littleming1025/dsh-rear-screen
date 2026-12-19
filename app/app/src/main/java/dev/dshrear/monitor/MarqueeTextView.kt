package dev.dshrear.monitor

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.animation.LinearInterpolator
import android.widget.TextView

/**
 * Single-line TextView that horizontally scrolls text too long to fit, instead of
 * truncating it. Each loop pauses ~1s at the start and ~1s at the end so a person can
 * read the whole content on the small rear panel. If the text fits, it stays static.
 *
 * Used for fixed labels that may exceed the window (session title, option labels).
 */
class MarqueeTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = 0,
) : TextView(context, attrs, defStyle) {

    private val handler = Handler(Looper.getMainLooper())
    private var anim: ValueAnimator? = null
    private var range = 0
    private var forward = true

    /** False during super() construction: TextView.setText fires onTextChanged BEFORE our
     *  fields (handler, stepper) are initialised, so we must not touch them yet. */
    private var marqueeReady = false

    /** One scroll leg; after each leg we pause 1s at that end, then run again (reversed). */
    private val stepper: Runnable = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow() || range <= 0) return
            val target = if (forward) range else 0
            val dur = (range * 14L).coerceIn(1200L, 8000L)
            anim = ValueAnimator.ofInt(scrollX, target).apply {
                duration = dur
                interpolator = LinearInterpolator()
                addUpdateListener { scrollTo(it.animatedValue as Int, 0) }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (!isAttachedToWindow()) return
                        forward = !forward
                        handler.postDelayed(stepper, 1000) // 1s pause, then next leg
                    }
                })
                start()
            }
        }
    }

    init {
        setSingleLine(true)
        ellipsize = null
        setHorizontallyScrolling(true)
        includeFontPadding = false
        marqueeReady = true
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        if (marqueeReady) stop()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!marqueeReady) return
        if (hasWindowFocus) restart() else stop()
    }

    override fun onTextChanged(
        text: CharSequence?, start: Int, lengthBefore: Int, lengthAfter: Int,
    ) {
        super.onTextChanged(text, start, lengthBefore, lengthAfter)
        if (marqueeReady) restart()
    }

    /** Re-measure and (re)start the scroll loop after a text/layout change. */
    fun restart() {
        stop()
        scrollTo(0, 0)
        handler.post { beginIfLaidOut() }
    }

    private fun beginIfLaidOut() {
        if (!isAttachedToWindow()) return
        if (width == 0) { // not laid out yet — retry next frame
            handler.post { beginIfLaidOut() }
            return
        }
        range = (paint.measureText(text?.toString() ?: "") - width + paddingLeft + paddingRight)
            .toInt().coerceAtLeast(0)
        if (range <= 0) { scrollTo(0, 0); return }
        forward = true
        scrollTo(0, 0)
        handler.postDelayed(stepper, 1000) // initial 1s pause at the start
    }

    private fun stop() {
        anim?.cancel()
        anim = null
        handler.removeCallbacks(stepper)
    }
}