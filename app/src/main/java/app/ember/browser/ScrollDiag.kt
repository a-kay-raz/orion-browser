package app.ember.browser

import android.os.SystemClock
import android.view.Choreographer
import java.util.concurrent.atomic.AtomicLong

/**
 * Scroll frame timing readout (Settings -> Scroll check).
 *
 * Two earlier stuck-scroll theories (Glass capture, badge rebuild) were
 * refuted on the phone, so this measures instead of guessing: frame
 * intervals while the page is actually scrolling, plus how much time the
 * per-request intercept stages and the scroll handler itself took in the
 * same window. Counters only — no allocation, no disk, nothing runs while
 * the page is still (the frame callback stops ~1.5s after the last scroll
 * event), so the readout cannot be the jank it measures.
 */
object ScrollDiag {
    private val frames = AtomicLong()
    private val frameMsSum = AtomicLong()
    private val over17 = AtomicLong()
    private val over34 = AtomicLong()
    private val over50 = AtomicLong()
    private val over100 = AtomicLong()
    private val maxFrameMs = AtomicLong()
    private val scrollEvents = AtomicLong()
    private val mainScrollUs = AtomicLong()
    private val mainScrollMaxUs = AtomicLong()
    private val requests = AtomicLong()
    private val dnrMs = AtomicLong()
    private val dnrMaxMs = AtomicLong()
    private val wrMs = AtomicLong()
    private val wrMaxMs = AtomicLong()
    private val wrCalls = AtomicLong()
    private val adMs = AtomicLong()
    private val adMaxMs = AtomicLong()
    private val backdropCaptures = AtomicLong()
    private val badgeRefreshes = AtomicLong()
    private val pinRebuilds = AtomicLong()
    private val liftResizes = AtomicLong()

    @Volatile private var lastScrollAt = 0L
    private var frameRunning = false // main thread only
    private var lastFrameNs = 0L

    private val frameCb = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNs: Long) {
            val last = lastFrameNs
            lastFrameNs = frameTimeNs
            if (last != 0L) {
                val ms = (frameTimeNs - last) / 1_000_000L
                // A gap over a second is the page sitting still between
                // scrolls, not a stuck frame.
                if (ms in 1..1000) {
                    frames.incrementAndGet()
                    frameMsSum.addAndGet(ms)
                    if (ms > 17) over17.incrementAndGet()
                    if (ms > 34) over34.incrementAndGet()
                    if (ms > 50) over50.incrementAndGet()
                    if (ms > 100) over100.incrementAndGet()
                    bumpMax(maxFrameMs, ms)
                }
            }
            if (SystemClock.uptimeMillis() - lastScrollAt < 1500L) {
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                frameRunning = false
                lastFrameNs = 0L
            }
        }
    }

    private fun bumpMax(slot: AtomicLong, v: Long) {
        var cur = slot.get()
        while (v > cur && !slot.compareAndSet(cur, v)) cur = slot.get()
    }

    /** Main thread, from the page scroll handler / inner-scroller bridge. */
    fun onScroll() {
        scrollEvents.incrementAndGet()
        lastScrollAt = SystemClock.uptimeMillis()
        if (!frameRunning) {
            frameRunning = true
            lastFrameNs = 0L
            Choreographer.getInstance().postFrameCallback(frameCb)
        }
    }

    fun mainScrollDone(startNs: Long) {
        val us = (System.nanoTime() - startNs) / 1000L
        mainScrollUs.addAndGet(us)
        bumpMax(mainScrollMaxUs, us)
    }

    fun request() { requests.incrementAndGet() }
    fun dnrDone(startNs: Long) {
        val ms = (System.nanoTime() - startNs) / 1_000_000L
        dnrMs.addAndGet(ms); bumpMax(dnrMaxMs, ms)
    }
    fun wrDone(startNs: Long) {
        wrCalls.incrementAndGet()
        val ms = (System.nanoTime() - startNs) / 1_000_000L
        wrMs.addAndGet(ms); bumpMax(wrMaxMs, ms)
    }
    fun adDone(startNs: Long) {
        val ms = (System.nanoTime() - startNs) / 1_000_000L
        adMs.addAndGet(ms); bumpMax(adMaxMs, ms)
    }

    fun backdropCapture() { backdropCaptures.incrementAndGet() }
    fun badgeRefresh() { badgeRefreshes.incrementAndGet() }
    fun pinRebuild() { pinRebuilds.incrementAndGet() }
    fun liftResize() { liftResizes.incrementAndGet() }

    fun reset() {
        listOf(
            frames, frameMsSum, over17, over34, over50, over100, maxFrameMs,
            scrollEvents, mainScrollUs, mainScrollMaxUs, requests, dnrMs,
            dnrMaxMs, wrMs, wrMaxMs, wrCalls, adMs, adMaxMs,
            backdropCaptures, badgeRefreshes, pinRebuilds, liftResizes,
        ).forEach { it.set(0) }
    }

    fun summary(): String {
        val f = frames.get()
        val avg = if (f > 0) frameMsSum.get().toFloat() / f else 0f
        val se = scrollEvents.get()
        val mainAvgUs = if (se > 0) mainScrollUs.get() / se else 0
        return buildString {
            append("Frames ").append(f)
            append("  avg ").append(String.format("%.1f", avg)).append("ms")
            append("  max ").append(maxFrameMs.get()).append("ms\n")
            append("Slow frames  >17ms ").append(over17.get())
            append("  >34ms ").append(over34.get())
            append("  >50ms ").append(over50.get())
            append("  >100ms ").append(over100.get()).append('\n')
            append("Scroll events ").append(se)
            append("  handler avg ").append(mainAvgUs).append("us")
            append("  max ").append(mainScrollMaxUs.get()).append("us\n")
            append("Requests ").append(requests.get()).append('\n')
            append("DNR total ").append(dnrMs.get()).append("ms  max ").append(dnrMaxMs.get()).append("ms\n")
            append("webRequest ").append(wrCalls.get()).append(" calls")
            append("  total ").append(wrMs.get()).append("ms  max ").append(wrMaxMs.get()).append("ms\n")
            append("Adblock total ").append(adMs.get()).append("ms  max ").append(adMaxMs.get()).append("ms\n")
            append("Glass captures ").append(backdropCaptures.get())
            append("  badge refresh ").append(badgeRefreshes.get())
            append("  pin rebuild ").append(pinRebuilds.get())
            append("  lift resize ").append(liftResizes.get())
        }
    }

    /** One-line value for the Settings row. */
    fun shortSummary(): String {
        val f = frames.get()
        if (f == 0L) return "Scroll a page, then check"
        return "max ${maxFrameMs.get()}ms · ${over34.get()} slow / $f frames"
    }
}
