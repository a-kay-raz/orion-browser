package app.ember.browser.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LightingColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout

/**
 * The one AGSL backdrop lens floating Glass surfaces share (island pill,
 * bubble, plus, peek card, sheets at a tiny reflection-only scale): a throttled
 * half-resolution sample of what is behind the surface, drawn under its dark
 * near-opaque tint with a shader that blurs it hard, darkens it, and warps it
 * near the edges. Page text behind must never read through: blur + dark +
 * tint leave only a faint glow of colour. Refraction only: no specular
 * shine, no frost wash, at any clarity. The slider drives the warp strength.
 *
 * Text banding is designed out: the sample is half resolution (not a third or
 * quarter, where page text rasterised into stripes), the blur is a smooth
 * binomial kernel (not a sparse cross of ghost copies), there is no periodic
 * sine wave, dispersion/vibrancy are faint, and a sub-LSB dither breaks up the
 * 8-bit steps of the dark tint.
 *
 * Safety is the point: a failed/blank capture, a video surface that will not
 * rasterise, or Android below 13 all degrade to the dark tint alone (or the
 * heavily darkened sample) — never a crash, never a blank surface, and never
 * readable page text behind the glass.
 */
class LensState {
    var bitmap: Bitmap? = null
    /** Corner radii (8 values, Android order) or null for [radiusPx] all round. */
    var radii: FloatArray? = null
    var radiusPx = 0f
    /** How much the sample is darkened under the tint: hard, so even a white
     *  page's black text cannot form letter shapes through the tint. */
    var dark = 0.35f
    /** Base warp in dp at clarity 50; the slider scales it. */
    var strengthDp = 12f
    /** Edge zone the warp fades over, dp; 0 = half the surface height (pill). */
    var edgeDp = 0f
    /** Reflection-blur strength scale (sheets lower: menu text sits on it). */
    var reflScale = 1f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    private var shader: Shader? = null
    private val path = Path()
    private val rect = RectF()

    fun draw(c: Canvas, v: View) {
        val bmp = bitmap
        if (bmp == null || bmp.isRecycled || !Palette.glass || v.width == 0 || v.height == 0) return
        rect.set(0f, 0f, v.width.toFloat(), v.height.toFloat())
        path.reset()
        val r = radii
        if (r != null) path.addRoundRect(rect, r, Path.Direction.CW)
        else {
            val rad = radiusPx.coerceAtMost(v.height / 2f)
            path.addRoundRect(rect, rad, rad, Path.Direction.CW)
        }
        c.save(); c.clipPath(path)
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                val sh = (shader as? android.graphics.RuntimeShader)
                    ?: android.graphics.RuntimeShader(AGSL).also { shader = it }
                val bs = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                bs.setLocalMatrix(Matrix().apply {
                    setScale(v.width.toFloat() / bmp.width, v.height.toFloat() / bmp.height)
                })
                sh.setInputShader("image", bs)
                sh.setFloatUniform("size", v.width.toFloat(), v.height.toFloat())
                sh.setFloatUniform("strength",
                    v.dp(strengthDp) * (0.55f + 0.9f * Palette.clarity / 100f))
                sh.setFloatUniform("edge",
                    if (edgeDp > 0f) v.dp(edgeDp) else v.height / 2f)
                sh.setFloatUniform("dark", dark)
                // Reflection blur: slider-driven soft colour glow, safe band only
                sh.setFloatUniform("refl", reflScale * (0.15f + 0.85f * Palette.clarity / 100f))
                paint.shader = sh; paint.colorFilter = null
                c.drawRect(rect, paint)
            } else {
                // Pre-13 (no AGSL): the same sample, undistorted, darkened hard
                // (0x59 = x0.35, matching the shader's dark) under the tint.
                paint.shader = null
                paint.colorFilter = LightingColorFilter(0x595959, 0)
                c.drawBitmap(bmp, null, rect, paint)
            }
        }.onFailure { bitmap = null }
        c.restore()
    }

    companion object {
        /** Edge refraction: sample offset grows smoothly toward the rim. */
        const val AGSL = """
            uniform shader image;
            uniform float2 size;
            uniform float strength;
            uniform float edge;
            uniform float dark;
            uniform float refl;
            half4 main(float2 xy) {
                float e = min(min(xy.x, size.x - xy.x), min(xy.y, size.y - xy.y));
                float t = 1.0 - clamp(e / max(edge, 1.0), 0.0, 1.0);
                t = t * t * (3.0 - 2.0 * t);
                // Elliptical outward normal: continuous around the whole rim, so
                // the warp has no direction steps (and no sine wave — a periodic
                // tangential offset printed stripes through the text behind).
                float2 q = (xy - size * 0.5) / max(size * 0.5, float2(1.0));
                float2 n = q / max(length(q), 0.001);
                float2 off = n * t * strength;
                float2 p = xy + off;
                // Hard smooth 5x5 binomial blur (weights 1/4/6/4/1 of 16 per
                // axis): wide enough that letter shapes dissolve completely —
                // page text behind the glass must not read through — while the
                // binomial weights keep it ghost-free (no discrete offset
                // copies, no banding stripes).
                float bl = 2.6 + t * 1.8;
                half4 c = half4(0.0);
                // unrolled rows: dy -2..2, weights 1/4/6/4/1
                c += (image.eval(p + float2(-2.0 * bl, -2.0 * bl)) + image.eval(p + float2(2.0 * bl, -2.0 * bl))
                    + image.eval(p + float2(-2.0 * bl, 2.0 * bl)) + image.eval(p + float2(2.0 * bl, 2.0 * bl))) * 0.00390625;
                c += (image.eval(p + float2(-bl, -2.0 * bl)) + image.eval(p + float2(bl, -2.0 * bl))
                    + image.eval(p + float2(-bl, 2.0 * bl)) + image.eval(p + float2(bl, 2.0 * bl))
                    + image.eval(p + float2(-2.0 * bl, -bl)) + image.eval(p + float2(2.0 * bl, -bl))
                    + image.eval(p + float2(-2.0 * bl, bl)) + image.eval(p + float2(2.0 * bl, bl))) * 0.015625;
                c += (image.eval(p + float2(0.0, -2.0 * bl)) + image.eval(p + float2(0.0, 2.0 * bl))
                    + image.eval(p + float2(-2.0 * bl, 0.0)) + image.eval(p + float2(2.0 * bl, 0.0))) * 0.0234375;
                c += (image.eval(p + float2(-bl, -bl)) + image.eval(p + float2(bl, -bl))
                    + image.eval(p + float2(-bl, bl)) + image.eval(p + float2(bl, bl))) * 0.0625;
                c += (image.eval(p + float2(0.0, -bl)) + image.eval(p + float2(0.0, bl))
                    + image.eval(p + float2(-bl, 0.0)) + image.eval(p + float2(bl, 0.0))) * 0.09375;
                c += image.eval(p) * 0.140625;
                // Faint dispersion only, blended in: a full R/B channel swap at
                // 0.22 of the warp fringed every letter edge into colour bands.
                half r = mix(c.r, image.eval(p + off * 0.06).r, 0.5);
                half b = mix(c.b, image.eval(p - off * 0.06).b, 0.5);
                half3 col = half3(r, c.g, b);
                // Gentle vibrancy: Netvio's 1.20 saturation / 1.04 contrast
                // posterised smooth page gradients into visible steps.
                half lum = dot(col, half3(0.2126, 0.7152, 0.0722));
                col = mix(half3(lum), col, 1.06);
                col = (col - 0.5) * 1.01 + 0.5;
                // Overlay lift toward C4CEE2, kept faint (no shine), + depth: edges darken
                col = mix(col, half3(0.77, 0.81, 0.89), 0.03);
                col *= dark * (1.0 - 0.14 * t * t);
                // Reflection blur: the heavily blurred page colour glows back
                // through the glass, strongest toward the top, fading down —
                // soft colour only, letter shapes already dissolved by the blur.
                float glow = refl * (1.0 - 0.6 * xy.y / max(size.y, 1.0));
                col += col * glow;
                // Sub-LSB interleaved-gradient dither: breaks the 8-bit contour
                // bands of the dark tint without visible grain or shine.
                float ign = fract(52.9829189 * fract(dot(xy, float2(0.06711056, 0.00583715))));
                col += half3((ign - 0.5) / 255.0);
                return half4(clamp(col, 0.0, 1.0), 1.0);
            }
        """
    }
}

/**
 * Samples just [target]'s rectangle out of [source] (the page behind it), at
 * half size, by drawing the source into a small bitmap clipped and
 * translated so only that strip rasterises. Half size is the floor: at a
 * third or a quarter the page text itself rasterised into aliased stripes
 * that no upscale filtering could undo. The source must not contain the
 * target (page container / activity decor behind a dialog sheet), or the
 * sample would feed back into itself.
 *
 * Drawing a WebView into a software canvas can come back blank on some builds
 * (video surfaces especially), so the sample is validated: an all-transparent
 * capture is discarded and the surface keeps its dark tint alone. Any failure
 * disables sampling for the session. Callers throttle — never per frame.
 */
class LensSampler {
    private var bmp: Bitmap? = null
    private var broken = false
    /** The last sample was one flat colour (solid screen behind): lens adds nothing. */
    var uniform = false; private set

    fun capture(target: View, source: View, scale: Float = 0.5f): Bitmap? {
        if (broken || !Palette.glass || target.width == 0 || target.height == 0) return null
        return runCatching {
            // Rounded, not truncated: integer division skewed the aspect by a
            // pixel or two, and the upscale then stretched text unevenly.
            val bw = Math.round(target.width * scale).coerceAtLeast(1)
            val bh = Math.round(target.height * scale).coerceAtLeast(1)
            var b = bmp
            if (b == null || b.isRecycled || b.width != bw || b.height != bh) {
                b?.recycle()
                // ARGB_8888 always: RGB_565 anywhere in this path quantises the
                // dark tint into hard contour bands.
                b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).apply {
                    setHasMipMap(true)   // smooth minification when sampled warped
                }
                bmp = b
            }
            b.eraseColor(Color.TRANSPARENT)
            val tl = IntArray(2); val sl = IntArray(2)
            target.getLocationOnScreen(tl); source.getLocationOnScreen(sl)
            val canvas = Canvas(b)
            canvas.scale(bw.toFloat() / target.width, bh.toFloat() / target.height)
            canvas.translate(-(tl[0] - sl[0]).toFloat(), -(tl[1] - sl[1]).toFloat())
            source.draw(canvas)
            // Validate + flatness in one sparse scan (step scales with the
            // sample so the scan cost stays flat at half resolution).
            var opaque = false; var lo = 255; var hi = 0
            val stepX = (bw / 180).coerceAtLeast(2)
            val stepY = (bh / 120).coerceAtLeast(2)
            var y = 0
            while (y < bh) {
                var x = 0
                while (x < bw) {
                    val px = b.getPixel(x, y)
                    if (Color.alpha(px) > 8) {
                        opaque = true
                        val lum = (Color.red(px) + Color.green(px) + Color.blue(px)) / 3
                        if (lum < lo) lo = lum
                        if (lum > hi) hi = lum
                    }
                    x += stepX
                }
                y += stepY
            }
            uniform = opaque && hi - lo < 12
            if (opaque) b else null
        }.getOrElse { broken = true; null }
    }

    fun release() { bmp?.recycle(); bmp = null }
}

/** FrameLayout with the shared backdrop lens drawn under its background tint. */
open class LensFrameLayout(ctx: Context) : FrameLayout(ctx) {
    val lens = LensState()
    override fun draw(c: Canvas) { lens.draw(c, this); super.draw(c) }
}

/** LinearLayout with the shared backdrop lens drawn under its background tint. */
open class LensLinearLayout(ctx: Context) : LinearLayout(ctx) {
    val lens = LensState()
    override fun draw(c: Canvas) { lens.draw(c, this); super.draw(c) }
}
