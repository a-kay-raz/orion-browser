package app.ember.browser.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * Samsung Wallet-style card artwork, made from one colour: a rich diagonal gradient (the colour,
 * a hue-shifted partner, and a deep shade), a soft light bloom, and one big translucent shape —
 * a swoosh, chevrons or rings, picked by [seed] so every site keeps its own card.
 */
class CardArt(base: Int, private val seed: Int, private val radius: Float, private val kind: Kind = Kind.SITE) : Drawable() {
    enum class Kind { SITE, HOME, INCOGNITO }

    private val c1: Int; private val c2: Int; private val c3: Int
    init {
        // Glass cards are smoked glass: the site hue stays, its lightness drops, so a
        // bright green/pink wash never lights the card up (or the one behind it).
        fun darkTint(c: Int, f: Float): Int {
            if (!Palette.glass) return c
            val hsv = FloatArray(3); Color.colorToHSV(c, hsv); hsv[2] *= f
            return Color.HSVToColor(hsv)
        }
        when (kind) {
            Kind.HOME -> { c1 = darkTint(0xFF3B4BD8.toInt(), 0.55f); c2 = darkTint(0xFF8E5CF0.toInt(), 0.5f); c3 = 0xFF120F2E.toInt() }
            Kind.INCOGNITO -> { c1 = darkTint(0xFF4A3A7A.toInt(), 0.7f); c2 = darkTint(0xFF2A1F4A.toInt(), 0.8f); c3 = 0xFF0B0814.toInt() }
            Kind.SITE -> {
                val hsv = FloatArray(3); Color.colorToHSV(base, hsv)
                // greys (no real hue) get a cool slate instead of a dead grey
                if (hsv[1] < 0.15f) { hsv[0] = 225f; hsv[1] = 0.25f }
                hsv[1] = hsv[1].coerceIn(0.45f, 0.9f)
                c1 = darkTint(Color.HSVToColor(floatArrayOf((hsv[0] - 14f + 360f) % 360f, hsv[1], 0.95f)), 0.55f)
                c2 = darkTint(Color.HSVToColor(floatArrayOf((hsv[0] + 38f) % 360f, (hsv[1] * 0.95f), 0.78f)), 0.5f)
                c3 = Color.HSVToColor(floatArrayOf((hsv[0] + 70f) % 360f, hsv[1], 0.32f))
            }
        }
    }

    // Dither on the gradient paints: the Glass card's dark radial glow is a
    // slow ramp over near-black, exactly where 8-bit output bands hardest.
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val bloom = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val shape = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val stars = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val r = RectF()
    private val p = Path()

    private var glow1: Shader? = null; private var glow2: Shader? = null
    private var sw = 0f; private var sh = 0f

    // Rounded rects instead of a clipPath: an anti-aliased path clip is redone on every frame the
    // card moves (the deck animates a dozen of them), and it is the slowest thing to draw.
    override fun draw(c: Canvas) {
        val b = bounds
        val w = b.width().toFloat(); val h = b.height().toFloat()
        if (w <= 0f || h <= 0f) return
        if (w != sw || h != sh) {
            sw = w; sh = h
            // Glass: barely-there site tint on the dark card, no glow/shine;
            // other themes keep the bright wash.
            val g1 = if (Palette.glass) 0x14000000 else 0x8C000000.toInt()
            val g1b = if (Palette.glass) 0x05000000 else 0x26000000
            val g2 = if (Palette.glass) 0x08000000 else 0x33000000
            glow1 = RadialGradient(w * 0.05f, 0f, w * 0.95f,
                intArrayOf((c1 and 0x00FFFFFF) or g1, (c1 and 0x00FFFFFF) or g1b, 0x00000000), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
            glow2 = RadialGradient(w, h, w * 0.7f, intArrayOf((c2 and 0x00FFFFFF) or g2, 0x00000000), null, Shader.TileMode.CLAMP)
        }
        r.set(0f, 0f, w, h)
        c.save()
        c.translate(b.left.toFloat(), b.top.toFloat())

        // minimal: a graphite card lit by the site's colour from the top-left corner,
        // with a fainter echo of its partner hue at the far end
        fill.shader = null; fill.color = Palette.CARD
        c.drawRoundRect(r, radius, radius, fill)
        bloom.shader = glow1; c.drawRoundRect(r, radius, radius, bloom)
        bloom.shader = glow2; c.drawRoundRect(r, radius, radius, bloom)
        if (kind == Kind.INCOGNITO) { // incognito: a few quiet stars, inside the corners
            p.reset(); p.addRoundRect(r, radius, radius, Path.Direction.CW); c.clipPath(p)
            var s = 7919 + seed
            for (k in 0 until 14) {
                s = (s * 1103515245 + 12345) and 0x7FFFFFFF
                val x = (s % 1000) / 1000f * w
                s = (s * 1103515245 + 12345) and 0x7FFFFFFF
                val y = (s % 1000) / 1000f * h
                stars.alpha = 40 + (s % 90)
                c.drawCircle(x, y, (1 + s % 2) * 0.9f, stars)
            }
        }
        c.restore()
    }

    companion object {
        /** The most vivid colour in an icon (YouTube → red), or null for grey/empty icons. */
        fun vivid(b: android.graphics.Bitmap?): Int? {
            if (b == null) return null
            val hsv = FloatArray(3)
            var best = 0f; var pick: Int? = null
            val step = (b.width / 16).coerceAtLeast(1)
            for (y in 0 until b.height step step) for (x in 0 until b.width step step) {
                val px = b.getPixel(x, y)
                if (Color.alpha(px) < 200) continue
                Color.colorToHSV(px, hsv)
                val score = hsv[1] * hsv[2]
                if (score > best) { best = score; pick = px }
            }
            return if (best > 0.35f) pick else null
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
