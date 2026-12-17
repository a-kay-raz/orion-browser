package app.ember.browser.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Path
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
 * uses Kyant0's colorControls matrix (saturation 1.5). What is NOT Kyant0 is
 * the backdrop capture: Kyant0 records a Compose layer, Osiris has no Compose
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

    /** Dark tint over the blurred backdrop: slider low = darker, high = clearer.
     *  At the default 50 the backdrop carries 55% — Zenith-like presence; the
     *  18dp blur keeps page text a shape, never readable. */
    fun tintAlpha(clarity: Int, extra: Float = 0f): Float =
        (0.65f - 0.40f * clarity.coerceIn(0, 100) / 100f + extra).coerceIn(0f, 1f)

    /** Navigation pill only: lighter than sheets, like the first Glass theme
     *  (63% slate tint at the default, page showing through). Backdrop alpha
     *  is 1-this: 42% at 0, 61% at 50, 80% at 100 — behind UI stays visible. */
    fun pillTintAlpha(clarity: Int): Float =
        (0.58f - 0.38f * clarity.coerceIn(0, 100) / 100f).coerceIn(0f, 1f)

    fun withAlpha(color: Int, alpha: Float): Int =
        Color.argb((alpha.coerceIn(0f, 1f) * 255).toInt(), Color.red(color), Color.green(color), Color.blue(color))

    /** A captured region of the page, in screen coordinates. */
    class Sample(val bmp: Bitmap, val scale: Float, val originX: Int, val originY: Int) {
        /** The part of the sample under [v], or null when it falls outside. */
        fun crop(v: View): Bitmap? {
            if (v.width == 0 || v.height == 0) return null
            val loc = IntArray(2); v.getLocationOnScreen(loc)
            val x = ((loc[0] - originX) * scale).toInt()
            val y = ((loc[1] - originY) * scale).toInt()
            val w = (v.width * scale).toInt().coerceAtLeast(1)
            val h = (v.height * scale).toInt().coerceAtLeast(1)
            if (x < 0 || y < 0 || x + w > bmp.width || y + h > bmp.height) return null
            return runCatching { Bitmap.createBitmap(bmp, x, y, w, h) }.getOrNull()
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
        val full = runCatching {
            Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: run { cb(null); return }
        val ok = runCatching {
            PixelCopy.request(window, rect, full, { result ->
                if (result != PixelCopy.SUCCESS) { full.recycle(); cb(null); return@request }
                val small = runCatching {
                    Bitmap.createScaledBitmap(full,
                        (rect.width() * scale).toInt().coerceAtLeast(1),
                        (rect.height() * scale).toInt().coerceAtLeast(1), true)
                }.getOrNull()
                if (small == null) { full.recycle(); cb(null); return@request }
                if (small !== full) full.recycle()
                if (isBlank(small)) { small.recycle(); cb(null) }
                else cb(Sample(small, scale, originX, originY))
            }, handler)
        }.isSuccess
        if (!ok) { full.recycle(); cb(null) }
    }

    /**
     * Capture the strip just above [view] (same size) and map it under the view:
     * floating surfaces (peek head, wallet pill, list search bar) get the Kyant0
     * blurred backdrop without capturing themselves. Falls back to the strip
     * below when there is no room above. Callback gets the cropped bitmap
     * (caller owns it) or null for drawn glass. Glass theme + incognito guards
     * live in [captureWindow] / the caller.
     */
    fun captureAbove(window: Window, view: View, handler: Handler, cb: (Bitmap?) -> Unit) {
        if (!supported || !samplingAllowed || !Palette.glass || view.width == 0 || view.height == 0 || !view.isShown) { cb(null); return }
        val decor = window.decorView
        val dLoc = IntArray(2); decor.getLocationOnScreen(dLoc)
        val vLoc = IntArray(2); view.getLocationOnScreen(vLoc)
        val x = vLoc[0] - dLoc[0]
        var y = vLoc[1] - dLoc[1] - view.height
        if (y < 0) y = vLoc[1] - dLoc[1] + view.height
        val rect = Rect(x, y, x + view.width, y + view.height)
        if (!rect.intersect(0, 0, decor.width, decor.height) || rect.height() < view.height) { cb(null); return }
        captureWindow(window, rect, 0.45f, vLoc[0], vLoc[1], handler) { sample ->
            val crop = sample?.crop(view)
            sample?.bmp?.recycle()
            cb(crop)
        }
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

    // Kyant0 colorControls matrix (effects/ColorFilter.kt), vibrancy = saturation 1.5.
    private fun vibrancyFilter(): ColorMatrixColorFilter {
        val saturation = 1.5f
        val invSat = 1f - saturation
        val r = 0.213f * invSat; val g = 0.715f * invSat; val b = 0.072f * invSat
        val s = saturation
        return ColorMatrixColorFilter(floatArrayOf(
            r + s, g, b, 0f, 0f,
            r, g + s, b, 0f, 0f,
            r, g, b + s, 0f, 0f,
            0f, 0f, 0f, 1f, 0f))
    }

    /**
     * The Kyant0 chain as one RenderEffect: vibrancy, then blur, then lens.
     * Slider drives blur strength (10dp at 0, 18dp at 50, 26dp at 100 — always
     * strong enough that page text behind is a blurred shape, never readable)
     * and lens refraction. [light] is the navigation pill: halka blur only
     * (7dp at 0, 5dp at 50, 3dp at 100, clearer as the slider rises) so the
     * UI behind the pill stays visible, as in the first Glass theme.
     * [radii] is Kyant0 cornerRadii order: TL, TR, BR, BL.
     */
    @SuppressLint("NewApi")
    fun effect(ctx: Context, clarity: Int, w: Int, h: Int, radii: FloatArray, light: Boolean = false): android.graphics.RenderEffect? {
        if (!supported || w <= 0 || h <= 0) return null
        return runCatching {
            val c = clarity.coerceIn(0, 100) / 100f
            val blurPx = ctx.dp(if (light) 7f - 4f * c else 10f + 16f * c)
            var e = android.graphics.RenderEffect.createColorFilterEffect(vibrancyFilter())
            e = android.graphics.RenderEffect.createChainEffect(
                android.graphics.RenderEffect.createBlurEffect(blurPx, blurPx, android.graphics.Shader.TileMode.CLAMP), e)
            if (lensSupported) {
                val shader = android.graphics.RuntimeShader(REFRACTION_SHADER)
                shader.setFloatUniform("size", w.toFloat(), h.toFloat())
                shader.setFloatUniform("offset", 0f, 0f)
                shader.setFloatUniform("cornerRadii", radii)
                shader.setFloatUniform("refractionHeight", ctx.dp(if (light) 10f + 4f * c else 12f + 8f * c))
                shader.setFloatUniform("refractionAmount", -ctx.dp(if (light) 12f + 8f * c else 18f + 14f * c))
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
    /** Navigation pill family: light blur, behind UI visible. Sheets stay strong. */
    var light = false
    /** Corner radii TL, TR, BR, BL in px (Kyant0 cornerRadii order). */
    var radii = FloatArray(4)
        set(v) { field = v; applyEffect(); invalidate() }
    private var sample: Bitmap? = null
    private val clip = Path()
    private val rf = RectF()

    init {
        scaleType = ScaleType.FIT_XY
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    val active get() = visibility == VISIBLE && sample != null

    /** Show [bmp] (owned by this view now) blurred; false = keep drawn glass. */
    fun setSample(bmp: Bitmap?): Boolean {
        if (bmp == null || !KyantGlass.supported) { clear(); return false }
        val old = sample
        sample = bmp
        setImageBitmap(bmp)
        visibility = VISIBLE
        applyEffect()
        if (old != null && old !== bmp && !old.isRecycled) old.recycle()
        return true
    }

    fun clear() {
        val old = sample; sample = null
        setImageBitmap(null)
        if (Build.VERSION.SDK_INT >= 31) setRenderEffect(null)
        visibility = GONE
        if (old != null && !old.isRecycled) old.recycle()
    }

    /** Slider moved: blur/lens strength follows without a new capture. */
    fun applyClarity() { if (active) applyEffect() }

    /** Backdrop strength from the slider; [extra] darkens text-heavy surfaces. */
    fun refreshAlpha(extra: Float = 0f) { alpha = 1f - KyantGlass.tintAlpha(Palette.clarity, extra) }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (active) applyEffect()
    }

    @SuppressLint("NewApi")
    private fun applyEffect() {
        if (!KyantGlass.supported || width == 0 || height == 0) return
        setRenderEffect(KyantGlass.effect(context, Palette.clarity, width, height, radii, light))
    }

    override fun onDraw(c: Canvas) {
        // Clip to the surface corners ourselves: a sheet is round on top only,
        // which a uniform outline cannot express.
        rf.set(0f, 0f, width.toFloat(), height.toFloat())
        clip.reset()
        clip.addRoundRect(rf, floatArrayOf(
            radii[0], radii[0], radii[1], radii[1], radii[2], radii[2], radii[3], radii[3]), Path.Direction.CW)
        c.save(); c.clipPath(clip); super.onDraw(c); c.restore()
    }
}
