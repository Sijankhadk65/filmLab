package com.sijan.filmlab

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.roundToInt

private const val CREAM = 0xFFE8DCC8.toInt()
private const val MUTED = 0xFF8A7F70.toInt()
private const val ACCENT = 0xFFE06A3A.toInt()

/**
 * A camera-style command dial: a scale of ticks printed on a slightly curved drum that you
 * drag (or fling) under a fixed index mark. It clicks (haptic tick) on every step, snaps to
 * steps, and a tap left or right of the mark moves one step. Major steps get a tick and a
 * label; the value under the mark is printed below.
 *
 * With an Auto slot ([setScale] autoSlot), step 0 is "AUTO", set apart from the rest of the
 * scale by a wider gap; the owner's readout decides what to print for it.
 * [dimmed] greys the whole dial out (a setting that currently has no effect).
 */
class DialView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val dp = resources.displayMetrics.density
    private var count = 1
    private var stepPx = 16 * dp
    private var label: (Int) -> String? = { null }
    private var major: (Int) -> Boolean = { true }
    private var readout: (Int) -> String = { "" }

    /** Called with the new step when the user turns the dial (not for [setValue]). */
    var onChange: ((Int) -> Unit)? = null
    var dimmed = false
        set(v) { if (field != v) { field = v; invalidate() } }
    private var autoSlot = false
    private val autoGap get() = maxOf(stepPx, 44 * dp)

    /** Scroll position of step [i]. */
    private fun posOf(i: Int): Float = if (autoSlot && i > 0) autoGap + (i - 1) * stepPx else if (autoSlot) 0f else i * stepPx
    /** Nearest step to scroll position [px]. */
    private fun indexAt(px: Float): Int = (if (!autoSlot) (px / stepPx).roundToInt()
        else if (px < autoGap / 2) 0 else 1 + ((px - autoGap) / stepPx).roundToInt()).coerceIn(0, count - 1)

    var value = 0; private set
    private var scrollPx = 0f

    private val scroller = OverScroller(ctx)
    private var dragging = false
    private var downX = 0f; private var lastX = 0f; private var moved = false
    private var velocity: VelocityTracker? = null
    private val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop
    private val minFling = ViewConfiguration.get(ctx).scaledMinimumFlingVelocity * 2

    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1 * dp }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; textSize = 11 * dp
        typeface = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
    }
    private val readoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; textSize = 17 * dp
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    }
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val mark = Path()
    private val arcRect = RectF()

    /**
     * Sets the scale: [n] steps [stepDp] apart. [label] gives a step's printed label (null for
     * none), [major] whether it gets a long tick, [readout] the text for the selected step.
     */
    fun setScale(n: Int, stepDp: Float, label: (Int) -> String?, major: (Int) -> Boolean, readout: (Int) -> String,
                 autoSlot: Boolean = false) {
        scroller.forceFinished(true); dragging = false
        this.autoSlot = autoSlot
        count = maxOf(1, n); stepPx = stepDp * dp
        this.label = label; this.major = major; this.readout = readout
        value = value.coerceIn(0, count - 1); scrollPx = posOf(value)
        contentDescription = readout(value)
        invalidate()
    }

    /** Moves the dial to [i] without reporting it. Ignored while the user is turning it. */
    fun setValue(i: Int) {
        if (dragging || !scroller.isFinished) return
        val v = i.coerceIn(0, count - 1)
        if (v == value && scrollPx == posOf(v)) return
        value = v; scrollPx = posOf(v)
        contentDescription = readout(v)
        invalidate()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        setMeasuredDimension(w, resolveSize((84 * dp).toInt(), heightSpec))
    }

    // ------------------------------------------------------------------ drawing

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val r = w * 2f                          // drum radius: a gentle curve
        val cx = w / 2
        val top = 10 * dp                       // the scale's top edge at the mark
        val cy = top + r
        val maxA = asin(((w / 2 + 8 * dp) / r).coerceAtMost(1f))
        val cosMax = cos(maxA)
        val majorLen = 14 * dp; val minorLen = 7 * dp
        val labelR = r - majorLen - 4 * dp - labelPaint.textSize
        val fg = if (dimmed) MUTED else CREAM

        // the drum's edge
        arcPaint.color = fg; arcPaint.alpha = 70
        arcRect.set(cx - r, cy - r, cx + r, cy + r)
        val maxDeg = Math.toDegrees(maxA.toDouble()).toFloat()
        c.drawArc(arcRect, -90 - maxDeg, 2 * maxDeg, false, arcPaint)

        // ticks and labels within the visible arc
        for (i in 0 until count) {
            val a = (posOf(i) - scrollPx) / r
            if (abs(a) > maxA) continue
            val fade = ((cos(a) - cosMax) / (1 - cosMax)).coerceIn(0f, 1f)
            val alpha = (40 + 215 * fade * fade).toInt()
            val isMajor = major(i)
            c.save()
            c.rotate(Math.toDegrees(a.toDouble()).toFloat(), cx, cy)
            tickPaint.color = fg; tickPaint.alpha = alpha
            tickPaint.strokeWidth = (if (isMajor) 1.6f else 1f) * dp
            c.drawLine(cx, cy - r, cx, cy - r + if (isMajor) majorLen else minorLen, tickPaint)
            (if (autoSlot && i == 0) "AUTO" else label(i))?.let { t ->
                labelPaint.color = if (i == value && !dimmed) ACCENT else fg
                labelPaint.alpha = alpha
                c.drawText(t, cx, cy - labelR, labelPaint)
            }
            c.restore()
        }

        // fixed index mark
        markPaint.color = if (dimmed) MUTED else ACCENT
        mark.reset()
        mark.moveTo(cx - 6 * dp, 0f); mark.lineTo(cx + 6 * dp, 0f); mark.lineTo(cx, top - 1 * dp); mark.close()
        c.drawPath(mark, markPaint)
        tickPaint.color = markPaint.color; tickPaint.alpha = 255; tickPaint.strokeWidth = 2 * dp
        c.drawLine(cx, top, cx, top + majorLen + 2 * dp, tickPaint)

        // value under the mark
        readoutPaint.color = if (dimmed) MUTED else CREAM
        val text = readout(value)
        c.drawText(text, cx, height - 8 * dp, readoutPaint)
    }

    // ------------------------------------------------------------------ touch

    private fun maxScroll() = posOf(count - 1)

    private fun moveTo(px: Float) {
        scrollPx = px.coerceIn(0f, maxScroll())
        val i = indexAt(scrollPx)
        if (i != value) {
            value = i
            contentDescription = readout(i)
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onChange?.invoke(i)
        }
        postInvalidateOnAnimation()
    }

    private fun snapTo(i: Int) {
        val target = posOf(i.coerceIn(0, count - 1))
        scroller.forceFinished(true)
        scroller.startScroll(scrollPx.roundToInt(), 0, (target - scrollPx).roundToInt(), 0, 160)
        postInvalidateOnAnimation()
    }

    private var settling = false   // a fling is running; snap when it ends

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            moveTo(scroller.currX.toFloat())
            if (scroller.isFinished && settling) { settling = false; snapTo(value) }
        } else if (settling) { settling = false; snapTo(value) }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true); settling = false
                dragging = true; moved = false; downX = e.x; lastX = e.x
                velocity?.recycle(); velocity = VelocityTracker.obtain().also { it.addMovement(e) }
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                velocity?.addMovement(e)
                if (!moved && abs(e.x - downX) > touchSlop) moved = true
                if (moved) moveTo(scrollPx - (e.x - lastX))
                lastX = e.x
            }
            MotionEvent.ACTION_UP -> {
                velocity?.addMovement(e)
                velocity?.computeCurrentVelocity(1000)
                val v = velocity?.xVelocity ?: 0f
                velocity?.recycle(); velocity = null
                dragging = false
                when {
                    !moved -> {
                        val side = e.x - width / 2f
                        if (abs(side) > 24 * dp) {
                            val i = (value + if (side > 0) 1 else -1).coerceIn(0, count - 1)
                            if (i != value) { performClick(); snapTo(i) }
                        }
                    }
                    abs(v) > minFling -> {
                        settling = true
                        scroller.fling(scrollPx.roundToInt(), 0, (-v).roundToInt(), 0, 0, maxScroll().roundToInt(), 0, 0)
                        postInvalidateOnAnimation()
                    }
                    else -> snapTo(value)
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                velocity?.recycle(); velocity = null
                dragging = false; snapTo(value)
            }
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}

/**
 * The exposure scale from a camera viewfinder: -3 … 0 … +3 in third stops, with a marker at
 * the shot's offset from auto exposure. Past the ends the marker becomes an arrow at that end.
 */
class ExposureMeterView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val dp = resources.displayMetrics.density
    /** Stops from auto exposure; null while there is no reading. */
    var ev: Float? = null
        set(v) { if (field != v) { field = v; invalidate() } }

    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = CREAM; strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = CREAM; textAlign = Paint.Align.CENTER; textSize = 10 * dp
        typeface = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
    }
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT }
    private val mark = Path()

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), resolveSize((30 * dp).toInt(), heightSpec))
    }

    override fun onDraw(c: Canvas) {
        val pad = 10 * dp
        val w = width - 2 * pad
        val x = { e: Float -> pad + (e + 3f) / 6f * w }
        val base = 15 * dp
        for (t in -9..9) {
            val big = t % 3 == 0
            tick.strokeWidth = (if (big) 1.5f else 1f) * dp
            tick.alpha = if (big) 255 else 150
            val xx = x(t / 3f)
            c.drawLine(xx, base - if (big) 6 * dp else 3 * dp, xx, base, tick)
            if (big) {
                val s = when { t == 0 -> "0"; t > 0 -> "+${t / 3}"; else -> "${t / 3}" }
                c.drawText(s, xx, base - 8 * dp, text)
            }
        }
        val e = ev ?: return
        mark.reset()
        val y = base + 3 * dp
        if (e > 3.17f || e < -3.17f) {            // off the scale: an arrow at that end
            val dir = if (e > 0) 1 else -1
            val tip = x(3f * dir) + dir * 7 * dp
            mark.moveTo(tip, y + 5 * dp); mark.lineTo(tip - dir * 9 * dp, y + 1 * dp); mark.lineTo(tip - dir * 9 * dp, y + 9 * dp)
        } else {
            val xx = x(e)
            mark.moveTo(xx, y); mark.lineTo(xx - 5 * dp, y + 8 * dp); mark.lineTo(xx + 5 * dp, y + 8 * dp)
        }
        mark.close()
        c.drawPath(mark, markPaint)
    }
}
