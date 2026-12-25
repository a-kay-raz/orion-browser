package app.ember.browser.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.view.PixelCopy
import android.view.View
import android.view.Window
import android.widget.ImageView

/**
 * Kyant0 backdrop, ported to plain Views.
 *
 * The effect code is Kyant0's (vendored in Zenith from Kyant0/backdrop v2.0.0,
 * Copyright 2025 Kyant0, Apache License 2.0): the lens refraction AGSL below is
 * verbatim, blur is the same RenderEffect Kyant0's blur() builds, and vibrancy
 * uses Kyant0's colorControls matrix reshaped for black blur (see
 * vibrancyFilter). What is NOT Kyant0 is
 * the backdrop capture: Kyant0 records a Compose layer, Orion has no Compose
 * (adding it would grow the APK by megabytes), so the page behind a surface is
 * sampled into a small bitmap and shown in a [KyantBackdrop] under the surface
 * tint, with the Kyant0 effect chain as that view's RenderEffect.
 *
 * Order matches Zenith's LiquidGlass: colorControls -> blur -> lens.
 * Highlight is deliberately off (no shine), chromatic aberration off.
 */
object KyantGlass {
    /** Blur + vibrancy need RenderEffect (API 31); the lens shader needs API 33. */
    val supported get() = Build.VERSION.SDK_INT >= 31
    val lensSupported get() = Build.VERSION.SDK_INT >= 33

    /** Off while an incognito tab is current: its page is never sampled. */
    var samplingAllowed = true

    /** Black-blur recipe (KING's exact values at the default slider 50):
     *  black opacity 60%, blur 24dp, dim 20%. The clarity slider only
     *  moves around those defaults: opacity 75/60/45%, blur 28/24/20dp,
     *  dim 30/20/10% at slider 0/50/100. */
    fun pillTintAlpha(clarity: Int): Float =
        (0.75f - 0.30f * clarity.coerceIn(0, 100) / 100f).coerceIn(0f, 1f)

    /** Blur radius in dp for every Glass blur surface. */
    fun blurDp(clarity: Int): Float = 28f - 8f * clarity.coerceIn(0, 100) / 100f

    /** Dim amount for every Glass blur surface (sheet window dim, menu
     *  scrim, and backdrop brightness where there is no window dim). */
    fun dimAmount(clarity: Int): Float =
        (0.30f - 0.20f * clarity.coerceIn(0, 100) / 100f).coerceIn(0f, 1f)

    /** Navigation pill family only (pill, bubble, plus, pinned icons):
     *  the page text behind must bleed through as shapes, so the blur is
     *  halka (8dp at slider 0, 5.25dp at 50, 2.5dp at 100) and the
     *  backdrop stronger (44/61/78%) than the menu/sheet recipe above,
     *  which keeps KING's 60% opacity / 24dp blur / 20% dim untouched.
     *  The tint under it stays near-black and neutral, so the bleed reads
     *  as smoked black glass, never milky frost. */
    fun pillBackdropAlpha(clarity: Int): Float =
        (0.44f + 0.34f * clarity.coerceIn(0, 100) / 100f).coerceIn(0f, 1f)

    fun pillBlurDp(clarity: Int): Float = 8f - 5.5f * clarity.coerceIn(0, 100) / 100f

    fun withAlpha(color: Int, alpha: Float): Int =
        Color.argb((alpha.coerceIn(0f, 1f) * 255).toInt(), Color.red(color), Color.green(color), Color.blue(color))

    /** A captured region of the page, in screen coordinates. */
    class Sample(val bmp: Bitmap, val scale: Float, val originX: Int, val originY: Int) {
        /** The part of the sample under [v], clamped to the sample, or null
         *  when it misses entirely. Clamping (not rejecting) is what keeps
         *  the bleed live while the pill grows: scrolling up expands the
         *  reading-mini pill, so by the time a capture lands the card is
         *  wider/taller than the strip sampled at mini size and the exact
         *  region fell outside — every frame was rejected and the bleed
         *  froze until the settle capture, while scrolling down (shrink)
         *  always stayed inside and updated live. A clamped crop stretches
         *  a touch mid-morph; the settle frame lands exact. */
        // Reused across the sequential per-surface crops of one capture
        // (main thread, each crop drawn before the next region is asked).
        private val loc = IntArray(2)
        private val r = Rect()
        fun region(v: View): Rect? {
            if (v.width == 0 || v.height == 0) return null
            v.getLocationOnScreen(loc)
            val x = ((loc[0] - originX) * scale).toInt()
            val y = ((loc[1] - originY) * scale).toInt()
            val w = (v.width * scale).toInt().coerceAtLeast(1)
            val h = (v.height * scale).toInt().coerceAtLeast(1)
            r.set(x, y, x + w, y + h)
            if (!r.intersect(0, 0, bmp.width, bmp.height) || r.width() <= 0 || r.height() <= 0) return null
            return r
        }
    }

    // Capture bitmaps are reused frame to frame: at scroll cadence a fresh
    // full-size + scaled bitmap per capture is pure GC churn. One capture is
    // in flight at a time (the island drops/queues behind backdropBusy), so a
    // single spare of each is enough; a re-entrant call just allocates its own.
    private var spareFull: Bitmap? = null
    private var spareSmall: Bitmap? = null
    // The downscale + blank check run on a background thread (see
    // captureWindow), the pool hand-back on the main thread: guard both.
    private val poolLock = Any()
    private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    // PixelCopy callback thread: scaling the strip and scanning it for
    // blankness on the main thread every 50ms was competing with the very
    // scroll the bleed is trying to stay live with.
    private val captureHandler: Handler by lazy {
        val t = android.os.HandlerThread("orion-glass-capture")
        t.start()
        Handler(t.looper)
    }

    private fun obtain(spare: Bitmap?, w: Int, h: Int): Bitmap? {
        if (spare != null && !spare.isRecycled && spare.width == w && spare.height == h) return spare
        spare?.recycle()
        return runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull()
    }

    /** Hand a finished sample's bitmap back for the next capture. */
    fun release(sample: Sample?) {
        val b = sample?.bmp ?: return
        synchronized(poolLock) {
            if (spareSmall == null || spareSmall!!.isRecycled) spareSmall = b else b.recycle()
        }
    }

    /**
     * Copy [rect] (window coordinates) of the real screen into a small bitmap
     * with PixelCopy. This is the only capture that sees the page: drawing a
     * hardware-accelerated WebView into a software canvas yields a blank bitmap
     * (the v0.9.15.20 bug — every sample was rejected and the drawn fallback
     * always showed). [originX]/[originY] is where the sample pretends to sit
     * on screen for cropping; the island samples the strip just above itself
     * and maps it under the pill, so the pill never captures itself.
     * Calls back with null only for a genuinely blank (transparent) capture.
     */
    fun captureWindow(window: Window, rect: Rect, scale: Float,
                      originX: Int, originY: Int, handler: Handler, cb: (Sample?) -> Unit) {
        if (!supported || !samplingAllowed || rect.width() <= 0 || rect.height() <= 0) { cb(null); return }
        val full = synchronized(poolLock) {
            val b = obtain(spareFull, rect.width(), rect.height())
            if (b != null) spareFull = null
            b
        } ?: run { cb(null); return }
        fun giveBackFull() = synchronized(poolLock) {
            if (spareFull == null) spareFull = full else full.recycle()
        }
        // PixelCopy lands on the capture thread; only the finished sample
        // is posted back to the caller's (main) handler for the view work.
        val ok = runCatching {
            PixelCopy.request(window, rect, full, { result ->
                if (result != PixelCopy.SUCCESS) { giveBackFull(); handler.post { cb(null) }; return@request }
                val sw = (rect.width() * scale).toInt().coerceAtLeast(1)
                val sh = (rect.height() * scale).toInt().coerceAtLeast(1)
                val small = synchronized(poolLock) {
                    val b = obtain(spareSmall, sw, sh)
                    if (b != null) spareSmall = null
                    b
                }
                if (small == null) { giveBackFull(); handler.post { cb(null) }; return@request }
                val c = Canvas(small)
                c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
                c.scale(scale, scale)
                c.drawBitmap(full, 0f, 0f, scalePaint)
                giveBackFull()
                if (isBlank(small)) {
                    synchronized(poolLock) {
                        if (spareSmall == null) spareSmall = small else small.recycle()
                    }
                    handler.post { cb(null) }
                } else handler.post { cb(Sample(small, scale, originX, originY)) }
            }, captureHandler)
        }.isSuccess
        if (!ok) { giveBackFull(); cb(null) }
    }

    /** True only when the capture is mostly transparent (nothing was copied).
     *  A solid-colour page is a valid backdrop — blurred white is glass too. */
    private fun isBlank(b: Bitmap): Boolean {
        var opaque = 0; var n = 0
        val stepX = (b.width / 12).coerceAtLeast(1); val stepY = (b.height / 8).coerceAtLeast(1)
        var y = stepY / 2
        while (y < b.height) {
            var x = stepX / 2
            while (x < b.width) {
                n++
                if (Color.alpha(b.getPixel(x, y)) > 200) opaque++
                x += stepX
            }
            y += stepY
        }
        return n == 0 || opaque < n / 2
    }

    // Kyant0 colorControls matrix (effects/ColorFilter.kt), reshaped for black
    // blur: saturation eased to 1.15 and the sampled page dimmed by
    // dimAmount (brightness 0.70 at slider 0, 0.80 at 50, 0.90 at 100).
    // The 60% black opacity itself comes from the tint/backdrop alpha
    // balance (pillTintAlpha), so a bright page reads as black glass,
    // never milky frost. The pill family ([pill]) runs half the dim
    // (brightness 0.85/0.90/0.95) and a touch more saturation so the
    // bleeding page text keeps its shape and colour over the black tint.
    // Cached per (clarity, pill): the menu page-blur animator rebuilds its
    // RenderEffect every frame of the 90/180ms ramp, and a fresh colour
    // matrix each frame was needless allocation.
    private var vibKey = -1
    private var vibFilter: ColorMatrixColorFilter? = null
    private fun vibrancyFilter(clarity: Int, pill: Boolean = false): ColorMatrixColorFilter {
        val key = clarity.coerceIn(0, 100) * 2 + if (pill) 1 else 0
        vibFilter?.let { if (key == vibKey) return it }
        val saturation = if (pill) 1.25f else 1.15f
        val dim = 1f - dimAmount(clarity) * if (pill) 0.5f else 1f
        val invSat = 1f - saturation
        val r = 0.213f * invSat; val g = 0.715f * invSat; val b = 0.072f * invSat
        val s = saturation
        val f = ColorMatrixColorFilter(floatArrayOf(
            (r + s) * dim, g * dim, b * dim, 0f, 0f,
            r * dim, (g + s) * dim, b * dim, 0f, 0f,
            r * dim, g * dim, (b + s) * dim, 0f, 0f,
            0f, 0f, 0f, 1f, 0f))
        vibKey = key; vibFilter = f
        return f
    }

    /** Page blur behind an open panel, Glass only: the same black-blur
     *  darkening as the pill backdrop, so the page around the menu is
     *  smoked black, not bright frost. */
    @SuppressLint("NewApi")
    fun blackBlurEffect(radiusPx: Float, clarity: Int): android.graphics.RenderEffect =
        android.graphics.RenderEffect.createChainEffect(
            android.graphics.RenderEffect.createBlurEffect(radiusPx, radiusPx, android.graphics.Shader.TileMode.CLAMP),
            android.graphics.RenderEffect.createColorFilterEffect(vibrancyFilter(clarity)))

    /**
     * The Kyant0 chain as one RenderEffect: vibrancy, then blur, then lens.
     * The expanded menu/dialog face ([hard]) runs KING's black blur: 24dp
     * at the default slider 50 (28dp at 0, 20dp at 100), page text behind
     * never forms. The navigation pill family runs the halka pill blur
     * ([pillBlurDp]) so the page text bleeds through as shapes.
     * [radii] is Kyant0 cornerRadii order: TL, TR, BR, BL.
     */
    @SuppressLint("NewApi")
    fun effect(ctx: Context, clarity: Int, w: Int, h: Int, radii: FloatArray, hard: Boolean = false): android.graphics.RenderEffect? {
        if (!supported || w <= 0 || h <= 0) return null
        return runCatching {
            val c = clarity.coerceIn(0, 100) / 100f
            val blurPx = ctx.dp(if (hard) blurDp(clarity) else pillBlurDp(clarity))
            var e = android.graphics.RenderEffect.createColorFilterEffect(vibrancyFilter(clarity, pill = !hard))
            e = android.graphics.RenderEffect.createChainEffect(
                android.graphics.RenderEffect.createBlurEffect(blurPx, blurPx, android.graphics.Shader.TileMode.CLAMP), e)
            if (lensSupported) {
                val shader = android.graphics.RuntimeShader(REFRACTION_SHADER)
                shader.setFloatUniform("size", w.toFloat(), h.toFloat())
                shader.setFloatUniform("offset", 0f, 0f)
                shader.setFloatUniform("cornerRadii", radii)
                shader.setFloatUniform("refractionHeight", ctx.dp(10f + 4f * c))
                shader.setFloatUniform("refractionAmount", -ctx.dp(12f + 8f * c))
                shader.setFloatUniform("depthEffect", 0f)
                e = android.graphics.RenderEffect.createChainEffect(
                    android.graphics.RenderEffect.createRuntimeShaderEffect(shader, "content"), e)
            }
            e
        }.getOrNull()
    }

    // Kyant0 RoundedRectSDF + RoundedRectRefractionShaderString, verbatim
    // (internal/Shaders.kt in the vendored backdrop).
    private const val REFRACTION_SHADER = """
uniform shader content;

uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;

float radiusAt(float2 coord, float4 radii) {
    if (coord.x >= 0.0) {
        if (coord.y <= 0.0) return radii.y;
        else return radii.z;
    } else {
        if (coord.y <= 0.0) return radii.x;
        else return radii.w;
    }
}

float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float outside = length(max(cornerCoord, 0.0)) - radius;
    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
    return outside + inside;
}

float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        return sign(coord) * normalize(max(cornerCoord, 0.0));
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}

float circleMap(float x) {
    return 1.0 - sqrt(1.0 - x * x);
}

half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(coord, cornerRadii);

    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) {
        return content.eval(coord);
    }
    sd = min(sd, 0.0);

    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize, gradRadius) + depthEffect * normalize(centeredCoord));

    float2 refractedCoord = coord + d * grad;
    return content.eval(refractedCoord);
}
"""
}

/**
 * The blurred page behind one glass surface. Sits as the first child under the
 * surface tint; hidden (drawn glass fallback) whenever there is no usable sample.
 */
@SuppressLint("ViewConstructor")
class KyantBackdrop(ctx: Context) : ImageView(ctx) {
    /** Corner radii TL, TR, BR, BL in px (Kyant0 cornerRadii order). */
    var radii = FloatArray(4)
        set(v) {
            if (!v.contentEquals(field)) {
                field = v
                clipRadii[0] = v[0]; clipRadii[1] = v[0]; clipRadii[2] = v[1]; clipRadii[3] = v[1]
                clipRadii[4] = v[2]; clipRadii[5] = v[2]; clipRadii[6] = v[3]; clipRadii[7] = v[3]
                applyEffect(); invalidate()
            }
        }
    private val clipRadii = FloatArray(8)
    private val drawCanvas = Canvas()
    private val dstRect = Rect()
    private var sample: Bitmap? = null
    // Double buffer: the next frame is drawn into [spare] while [sample] is
    // still on screen, then swapped in one step — the displayed bitmap is
    // never mutated or recycled under the GPU, so no torn/blank frame.
    private var spare: Bitmap? = null
    private val clip = Path()
    private val rf = RectF()
    // The effect chain (incl. the lens RuntimeShader) is built once per
    // clarity, not per captured frame: at scroll cadence a fresh shader per
    // frame is the jank, not the capture. Size/radii-only changes (the pill
    // morphing) keep the old effect and rebuild once the size settles —
    // swapping the RenderEffect mid-morph flashed one unblurred frame.
    private var effect: android.graphics.RenderEffect? = null
    // What the current effect was built for, compared field by field:
    // building a string key (with a radii join) on every captured frame
    // was allocation churn in the scroll path.
    private var effectW = -1
    private var effectH = -1
    private var effectRadii = FloatArray(4) { -1f }
    private var effectClarity = -1
    private var effectHard = false
    /** Expanded menu face: hard blur, page text behind never forms. */
    var hardBlur = false
        set(v) { if (field != v) { field = v; applyEffect() } }
    private var effectApplied = false
    private var effectForce = false
    private val effectSettle = Runnable { effectForce = true; applyEffect() }

    /** Backdrop strength the island wants; the view fades to it on first
     *  show instead of popping over the drawn tint. */
    var targetAlpha = 1f
        set(v) {
            field = v
            if (active && !fadingIn) alpha = v
        }
    private var fadingIn = false

    init {
        scaleType = ScaleType.FIT_XY
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    val active get() = visibility == VISIBLE && sample != null

    /** Show the part of [s] under [v], blurred. A failed/blank capture or a
     *  crop that misses during the pill morph keeps the last good frame on
     *  screen (stretched by FIT_XY) instead of flashing the drawn tint;
     *  only [clear] (incognito, theme off, detach) hides it. */
    fun setSample(s: KyantGlass.Sample?, v: View): Boolean {
        val region = s?.region(v)
        if (s == null || region == null || !KyantGlass.supported) return active
        var bmp = spare
        if (bmp == null || bmp.isRecycled || bmp.width != region.width() || bmp.height != region.height()) {
            bmp?.recycle()
            bmp = runCatching {
                Bitmap.createBitmap(region.width(), region.height(), Bitmap.Config.ARGB_8888)
            }.getOrNull() ?: run { spare = null; return active }
        }
        dstRect.set(0, 0, bmp.width, bmp.height)
        drawCanvas.setBitmap(bmp)
        drawCanvas.drawBitmap(s.bmp, region, dstRect, null)
        drawCanvas.setBitmap(null)
        // Swap only once the new frame is fully drawn.
        val wasActive = active
        spare = sample
        sample = bmp
        setImageBitmap(bmp)
        visibility = VISIBLE
        applyEffect()
        if (!wasActive) {
            // First frame fades in over the drawn tint, no pop.
            animate().cancel()
            alpha = 0f; fadingIn = true
            animate().alpha(targetAlpha).setDuration(140)
                .withEndAction { fadingIn = false; alpha = targetAlpha }.start()
        } else if (!fadingIn) alpha = targetAlpha
        invalidate()
        return true
    }

    /** Ease to a new strength (menu/dialog face opens or closes) instead of
     *  popping; the frozen frame itself does not change. */
    fun fadeToAlpha(v: Float) {
        if (!active) { targetAlpha = v; return }
        fadingIn = true
        targetAlpha = v  // setter leaves alpha alone while fadingIn
        animate().cancel()
        animate().alpha(v).setDuration(200)
            .withEndAction { fadingIn = false; alpha = targetAlpha }.start()
    }

    fun clear() {
        animate().cancel(); fadingIn = false
        removeCallbacks(effectSettle); effectForce = false
        val old = sample; sample = null
        val sp = spare; spare = null
        setImageBitmap(null)
        if (Build.VERSION.SDK_INT >= 31) setRenderEffect(null)
        effectApplied = false
        visibility = GONE
        if (old != null && !old.isRecycled) old.recycle()
        if (sp != null && !sp.isRecycled) sp.recycle()
    }

    /** Slider moved: blur/lens strength follows without a new capture. */
    fun applyClarity() { if (active) applyEffect() }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (active) applyEffect()
    }

    @SuppressLint("NewApi")
    private fun applyEffect() {
        if (!KyantGlass.supported || width == 0 || height == 0) return
        val same = width == effectW && height == effectH &&
            Palette.clarity == effectClarity && hardBlur == effectHard &&
            radii.contentEquals(effectRadii)
        if (!same) {
            if (effect != null && Palette.clarity == effectClarity && hardBlur == effectHard && !effectForce) {
                // Only the size/radii moved (pill morph): keep the current
                // effect on screen and rebuild once the size settles, so
                // the swap never flashes an unblurred frame mid-morph.
                removeCallbacks(effectSettle)
                postDelayed(effectSettle, 140)
            } else {
                removeCallbacks(effectSettle)
                effectForce = false
                effectW = width; effectH = height
                effectRadii = radii.copyOf()
                effectClarity = Palette.clarity
                effectHard = hardBlur
                effect = KyantGlass.effect(context, Palette.clarity, width, height, radii, hardBlur)
                effectApplied = false
            }
        }
        if (!effectApplied) { setRenderEffect(effect); effectApplied = true }
    }

    override fun onDraw(c: Canvas) {
        // Clip to the pill corners ourselves.
        rf.set(0f, 0f, width.toFloat(), height.toFloat())
        clip.reset()
        clip.addRoundRect(rf, clipRadii, Path.Direction.CW)
        c.save(); c.clipPath(clip); super.onDraw(c); c.restore()
    }
}
