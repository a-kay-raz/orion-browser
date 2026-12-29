package app.ember.browser.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.os.Build
import android.text.SpannableString
import android.text.Spanned
import android.text.style.TypefaceSpan
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.TextView

/**
 * The pill's title in Unbounded, animated whenever it changes. Two moods, taking turns:
 *  - WRITE: a pen traces every letter's outline left to right, then the ink fills in;
 *  - WAVE: letters ripple in one by one, morphing thin → heavy → settled (Unbounded is a variable
 *    font, so the weight really changes).
 */
class FunkyText(ctx: Context) : TextView(ctx) {
    private var shown: CharSequence = ""
    private var anim: ValueAnimator? = null
    private var turn = 0

    fun show(text: CharSequence) {
        if (text.toString() == shown.toString()) return
        shown = text
        removeCallbacks(writeRun); anim?.cancel(); writing = false
        setText(text)
        if (text.isEmpty() || !isAttachedToWindow) return
        if (turn++ % 2 == 0 || Build.VERSION.SDK_INT < 28) write() else wave(text)
    }

    // ------------------------------------------------------------------ write

    private var writing = false
    private var progress = 0f
    private val contours = ArrayList<Path>()
    private val lengths = ArrayList<Float>()
    private var total = 0f
    private val seg = Path()
    private val pm = PathMeasure()
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private var ox = 0f; private var oy = 0f

    private val writeRun = Runnable {
        if (!isAttachedToWindow || !writing || width == 0) { writing = false; invalidate(); return@Runnable }
        if ((layout?.lineCount ?: 1) > 1) { writing = false; invalidate(); if (Build.VERSION.SDK_INT >= 28) wave(shown); return@Runnable }
        buildOutline()
        if (total <= 0f) { writing = false; invalidate(); return@Runnable }
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1000L + 50L * shown.length.coerceAtMost(20); interpolator = PathInterpolator(0.35f, 0f, 0.25f, 1f)
            addUpdateListener { progress = it.animatedValue as Float; invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) { writing = false; invalidate() }
            })
            start()
        }
    }

    private fun write() {
        writing = true; progress = 0f; invalidate()   // hide the plain text until the pen starts
        removeCallbacks(writeRun)
        post(writeRun)
    }

    /** The title's glyph outlines, placed where TextView draws them, split into separate strokes. */
    private fun buildOutline() {
        contours.clear(); lengths.clear(); total = 0f
        val p = paint
        val l = layout
        val raw = shown.toString()
        val str = if (l != null && l.lineCount > 0) {
            val end = l.getLineEnd(0)
            val ellip = l.getEllipsisCount(0)
            if (ellip > 0) {
                val start = l.getLineStart(0)
                val ellStart = (start + l.getEllipsisStart(0)).coerceIn(start, raw.length)
                raw.substring(start, ellStart) + "…"
            } else raw.substring(l.getLineStart(0).coerceAtLeast(0), end.coerceAtMost(raw.length))
        } else raw
        if (l != null) {
            ox = totalPaddingLeft + l.getLineLeft(0)
            oy = extendedPaddingTop + l.getLineBaseline(0).toFloat() + if (gravity and android.view.Gravity.VERTICAL_GRAVITY_MASK == android.view.Gravity.CENTER_VERTICAL)
                ((height - extendedPaddingTop - extendedPaddingBottom - l.height) / 2f).coerceAtLeast(0f) else 0f
        } else {
            val fm = p.fontMetrics
            ox = totalPaddingLeft.toFloat(); oy = (height - (fm.descent - fm.ascent)) / 2 - fm.ascent
        }
        val all = Path()
        p.getTextPath(str, 0, str.length, 0f, 0f, all)
        val m = PathMeasure(all, false)
        do {
            val len = m.length
            if (len > 0f) {
                val c = Path(); m.getSegment(0f, len, c, true)
                contours.add(c); lengths.add(len); total += len
            }
        } while (m.nextContour())
    }

    override fun onDraw(c: Canvas) {
        if (!writing) { super.onDraw(c); return }
        val col = currentTextColor
        // 0 → 0.75: the pen traces the outlines; 0.5 → 1: the ink fills in underneath
        val fill = ((progress - 0.5f) / 0.5f).coerceIn(0f, 1f)
        if (fill > 0f) {
            val sc = c.saveLayerAlpha(scrollX.toFloat(), 0f, scrollX + width.toFloat(), height.toFloat(), (255 * fill).toInt())
            super.onDraw(c)
            c.restoreToCount(sc)
        }
        val reach = total * (progress / 0.75f).coerceAtMost(1f)
        if (reach <= 0f) return
        pen.color = col; pen.strokeWidth = textSize * 0.055f
        pen.alpha = (255 * (1f - fill * 0.85f)).toInt()
        c.save(); c.clipRect(scrollX, 0, scrollX + width, height); c.translate(scrollX + ox, oy)
        var acc = 0f
        for (i in contours.indices) {
            if (acc >= reach) break
            val len = lengths[i]
            val upto = (reach - acc).coerceAtMost(len)
            if (upto >= len) c.drawPath(contours[i], pen)
            else { seg.reset(); pm.setPath(contours[i], false); pm.getSegment(0f, upto, seg, true); c.drawPath(seg, pen) }
            acc += len
        }
        c.restore()
    }

    // ------------------------------------------------------------------ wave

    @androidx.annotation.RequiresApi(28)
    private fun wave(text: CharSequence) {
        val raw = text.toString()
        val starts = ArrayList<Int>(raw.length)
        val ends = ArrayList<Int>(raw.length)
        var idx = 0
        while (idx < raw.length) {
            val step = Character.charCount(Character.codePointAt(raw, idx))
            starts.add(idx); ends.add((idx + step).coerceAtMost(raw.length))
            idx += step
        }
        val n = starts.size
        if (n == 0) return
        val lastWeights = IntArray(n) { -1 }
        val s = SpannableString(text)
        val spans = arrayOfNulls<TypefaceSpan>(n)
        val stagger = 38f; val each = 520f
        val total = each + stagger * (n - 1).coerceAtMost(24)
        anim = ValueAnimator.ofFloat(0f, total).apply {
            duration = total.toLong(); interpolator = LinearInterpolator()
            addUpdateListener { a ->
                val ms = a.animatedValue as Float
                var changed = false
                for (i in 0 until n) {
                    val t = ((ms - stagger * i.coerceAtMost(24)) / each).coerceIn(0f, 1f)
                    val w = (weightAt(t) / 50) * 50
                    if (w != lastWeights[i]) {
                        lastWeights[i] = w
                        spans[i]?.let { s.removeSpan(it) }
                        val sp = TypefaceSpan(Kit.funky(w))
                        spans[i] = sp
                        s.setSpan(sp, starts[i], ends[i], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        changed = true
                    }
                }
                if (changed) setText(s)
            }
            addListener(object : AnimatorListenerAdapter() {
                var cancelled = false
                override fun onAnimationCancel(a: Animator) { cancelled = true }
                override fun onAnimationEnd(a: Animator) { if (!cancelled) setText(text) }
            })
            start()
        }
    }

    /** thin (200) → overshoot to 900 → settle on 600, with an ease on each leg. */
    private fun weightAt(t: Float): Int = when {
        t <= 0f -> 200
        t < 0.55f -> { val k = t / 0.55f; 200 + (700 * (1 - (1 - k) * (1 - k))).toInt() }
        else -> { val k = (t - 0.55f) / 0.45f; 900 - (300 * k * k * (3 - 2 * k)).toInt() }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(writeRun); anim?.cancel(); writing = false
    }
}
