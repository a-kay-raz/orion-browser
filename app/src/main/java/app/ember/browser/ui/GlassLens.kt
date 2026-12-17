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
 * The one AGSL backdrop lens every floating Glass surface shares (island pill,
 * bubble, plus, bottom sheets, peek card): a throttled, downscaled sample of
 * what is behind the surface, drawn under its clear tint with a shader that
 * warps the sample near the edges — the wavy refraction of the reference
 * screenshot. Refraction only: no specular shine, no frost wash, at any
 * clarity. The intensity slider drives the warp strength.
 *
 * Safety is the point: a failed/blank capture, a video surface that will not
 * rasterise, or Android below 13 all degrade to clear tint over the live page
 * (or the undistorted sample) — never a crash, never a blank surface.
 */
class LensState {
    var bitmap: Bitmap? = null
    /** Corner radii (8 values, Android order) or null for [radiusPx] all round. */
    var radii: FloatArray? = null
    var radiusPx = 0f
    /** How much the sample is darkened under the tint (white page, white ink). */
    var dark = 0.88f
    /** Base warp in dp at clarity 50; the slider scales it. */
    var strengthDp = 16f
    /** Edge zone the warp fades over, dp; 0 = half the surface height (pill). */
    var edgeDp = 0f

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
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
                paint.shader = sh; paint.colorFilter = null
                c.drawRect(rect, paint)
            } else {
                // Pre-13 (no AGSL): the same sample, undistorted, slightly dark.
                paint.shader = null
                paint.colorFilter = LightingColorFilter(0xE0E0E0, 0)
                c.drawBitmap(bmp, null, rect, paint)
            }
        }.onFailure { bitmap = null }
        c.restore()
    }

    companion object {
        /** Edge refraction: sample offset grows toward the rim, wavy along it. */
        const val AGSL = """
            uniform shader image;
            uniform float2 size;
            uniform float strength;
            uniform float edge;
            uniform float dark;
            half4 main(float2 xy) {
                float e = min(min(xy.x, size.x - xy.x), min(xy.y, size.y - xy.y));
                float t = 1.0 - clamp(e / max(edge, 1.0), 0.0, 1.0);
                t = t * t * (3.0 - 2.0 * t);
                float2 dir = xy - size * 0.5;
                float2 n = dir / max(length(dir), 1.0);
                float2 tang = float2(-n.y, n.x);
                float wave = sin((xy.x * 0.9 + xy.y * 1.7) * 0.055) * 0.22;
                float2 off = (n + tang * wave) * t * strength;
                float2 p = xy + off;
                // Netvio optical blur (~11dp chrome): wide soft taps, centre stays clearest
                float bl = 2.0 + t * 5.0;
                half4 c = image.eval(p) * 0.40
                    + image.eval(p + float2(bl, 0.0)) * 0.15
                    + image.eval(p - float2(bl, 0.0)) * 0.15
                    + image.eval(p + float2(0.0, bl)) * 0.15
                    + image.eval(p - float2(0.0, bl)) * 0.15;
                // dispersion 0.22 (Netvio chrome): R/B split along the warp
                half r = image.eval(p + off * 0.22).r;
                half b = image.eval(p - off * 0.22).b;
                half3 col = half3(r, c.g, b);
                // vibrancy: saturation 1.20, contrast 1.04 (Netvio backdrop matrix)
                half lum = dot(col, half3(0.2126, 0.7152, 0.0722));
                col = mix(half3(lum), col, 1.20);
                col = (col - 0.5) * 1.04 + 0.5;
                // overlay lift toward C4CEE2, kept faint (no shine), + depth: edges darken
                col = mix(col, half3(0.77, 0.81, 0.89), 0.06);
                col *= dark * (1.0 - 0.26 * t * t);
                return half4(col, 1.0);
            }
        """
    }
}

/**
 * Samples just [target]'s rectangle out of [source] (the page behind it), at a
 * fraction of the size, by drawing the source into a small bitmap clipped and
 * translated so only that strip rasterises. The source must not contain the
 * target (page container / activity decor behind a dialog sheet), or the
 * sample would feed back into itself.
 *
 * Drawing a WebView into a software canvas can come back blank on some builds
 * (video surfaces especially), so the sample is validated: an all-transparent
 * capture is discarded and the surface keeps its clear tint over the live
 * page. Any failure disables sampling for the session. Callers throttle —
 * never per frame.
 */
class LensSampler {
    private var bmp: Bitmap? = null
    private var broken = false
    /** The last sample was one flat colour (solid screen behind): lens adds nothing. */
    var uniform = false; private set

    fun capture(target: View, source: View, divisor: Int = 3): Bitmap? {
        if (broken || !Palette.glass || target.width == 0 || target.height == 0) return null
        return runCatching {
            val bw = (target.width / divisor).coerceAtLeast(1)
            val bh = (target.height / divisor).coerceAtLeast(1)
            var b = bmp
            if (b == null || b.isRecycled || b.width != bw || b.height != bh) {
                b?.recycle()
                b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                bmp = b
            }
            b.eraseColor(Color.TRANSPARENT)
            val tl = IntArray(2); val sl = IntArray(2)
            target.getLocationOnScreen(tl); source.getLocationOnScreen(sl)
            val canvas = Canvas(b)
            canvas.scale(bw.toFloat() / target.width, bh.toFloat() / target.height)
            canvas.translate(-(tl[0] - sl[0]).toFloat(), -(tl[1] - sl[1]).toFloat())
            source.draw(canvas)
            // Validate + flatness in one sparse scan.
            var opaque = false; var lo = 255; var hi = 0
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
                    x += 4
                }
                y += 2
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
