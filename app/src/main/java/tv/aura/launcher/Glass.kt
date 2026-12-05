package tv.aura.launcher

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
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
import android.graphics.Typeface
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Placa de "liquid glass": sticla fumurie translucida, corp alb in degrade,
 * margine luminoasa (mai puternica sus), stralucire difuza si o raza de lumina
 * care traverseaza placa la focus.
 */
class GlassTileDrawable(private val radius: Float, private val density: Float) : Drawable() {

    /** 0 = normal, 1 = selectat. */
    var focus = 0f
        set(v) {
            field = v
            invalidateSelf()
        }

    /** Pozitia razei de lumina (0..1); in afara intervalului nu se deseneaza. */
    var sheen = -1f
        set(v) {
            field = v
            invalidateSelf()
        }

    private val rect = RectF()
    private val rim = RectF()
    private val clip = Path()
    private val base = Paint(Paint.ANTI_ALIAS_FLAG)
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val glint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun lerp(a: Float, b: Float) = a + (b - a) * focus
    private fun white(a: Float) = Color.argb(a.toInt().coerceIn(0, 255), 255, 255, 255)

    override fun draw(c: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        rect.set(b)
        val w = rect.width()
        val h = rect.height()

        // 1. baza fumurie: tine logo-ul alb lizibil si peste fundaluri luminoase
        base.color = Color.argb(lerp(70f, 40f).toInt(), 8, 10, 18)
        c.drawRoundRect(rect, radius, radius, base)

        // 2. corpul sticlei: alb mai intens sus, aproape transparent jos
        body.shader = LinearGradient(
            0f, rect.top, 0f, rect.bottom,
            white(lerp(46f, 88f)), white(lerp(12f, 34f)), Shader.TileMode.CLAMP
        )
        c.drawRoundRect(rect, radius, radius, body)

        // 3. stralucire difuza din coltul de sus-stanga
        glow.shader = RadialGradient(
            rect.left + w * 0.22f, rect.top, max(w, h) * 0.75f,
            white(lerp(34f, 60f)), Color.TRANSPARENT, Shader.TileMode.CLAMP
        )
        c.drawRoundRect(rect, radius, radius, glow)

        // 4. marginea luminoasa (refractia de pe muchie)
        val sw = density * lerp(1f, 2f)
        edge.strokeWidth = sw
        rim.set(rect)
        rim.inset(sw / 2f, sw / 2f)
        edge.shader = LinearGradient(
            0f, rect.top, 0f, rect.bottom,
            intArrayOf(white(lerp(150f, 245f)), white(lerp(28f, 90f)), white(lerp(60f, 160f))),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
        )
        c.drawRoundRect(rim, radius - sw / 2f, radius - sw / 2f, edge)

        // 5. raza de lumina la focus
        val s = sheen
        if (s in 0f..1f) {
            clip.reset()
            clip.addRoundRect(rect, radius, radius, Path.Direction.CW)
            c.save()
            c.clipPath(clip)
            val x = rect.left - w * 0.6f + (w * 2.2f) * s
            glint.shader = LinearGradient(
                x - w * 0.22f, rect.top, x + w * 0.22f, rect.bottom,
                intArrayOf(Color.TRANSPARENT, white(70f * (1f - s * 0.4f)), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP
            )
            c.drawRect(rect, glint)
            c.restore()
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Transforma iconitele si bannerele aplicatiilor in logo-uri albe pe fundal transparent. */
object GlassIcons {

    /** Incearca bannerul (logo lat), apoi iconita; null daca nu se poate extrage un logo curat. */
    fun glyph(banner: Drawable?, icon: Drawable?): Bitmap? {
        if (banner != null) {
            render(banner, 400, 225)?.let { b -> process(b)?.let { return finish(it) } }
        }
        if (icon != null) {
            val fg = (icon as? AdaptiveIconDrawable)?.foreground
            if (fg != null) {
                render(fg, 216, 216)?.let { b -> process(b)?.let { return finish(it) } }
            }
            render(icon, 216, 216)?.let { b -> process(b)?.let { return finish(it) } }
        }
        return null
    }

    /** Rezerva: numele aplicatiei scris cu alb. */
    fun textGlyph(label: String): Bitmap {
        val text = if (label.length > 14) label.substring(0, 13) + "…" else label
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.WHITE
        p.textSize = 64f
        p.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val tw = max(1f, p.measureText(text))
        val bmp = Bitmap.createBitmap(tw.toInt() + 8, 84, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawText(text, 4f, 64f, p)
        return finish(bmp)
    }

    private fun render(d: Drawable, w: Int, h: Int): Bitmap? {
        return try {
            val dr = d.constantState?.newDrawable()?.mutate() ?: d
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val old = dr.copyBounds()
            dr.setBounds(0, 0, w, h)
            dr.draw(Canvas(bmp))
            dr.bounds = old
            bmp
        } catch (t: Throwable) {
            null
        }
    }

    private fun a(p: Int) = p ushr 24

    /** Culoarea dominanta (histograma pe 4 biti/canal) si cota ei. */
    private fun dominant(px: IntArray, idx: IntArray): Pair<Int, Float> {
        if (idx.isEmpty()) return Pair(0, 0f)
        val hist = IntArray(4096)
        for (i in idx) {
            val p = px[i]
            hist[((p shr 20) and 0xF shl 8) or ((p shr 12) and 0xF shl 4) or ((p shr 4) and 0xF)]++
        }
        var best = 0
        for (k in hist.indices) if (hist[k] > hist[best]) best = k
        var r = 0L
        var g = 0L
        var bl = 0L
        var n = 0
        for (i in idx) {
            val p = px[i]
            val k = ((p shr 20) and 0xF shl 8) or ((p shr 12) and 0xF shl 4) or ((p shr 4) and 0xF)
            if (k == best) {
                r += (p shr 16) and 0xFF
                g += (p shr 8) and 0xFF
                bl += p and 0xFF
                n++
            }
        }
        val col = Color.rgb((r / n).toInt(), (g / n).toInt(), (bl / n).toInt())
        return Pair(col, hist[best].toFloat() / idx.size)
    }

    /** Pixelii apropiati de culoarea de fundal devin transparenti, restul devin albi. */
    private fun key(px: IntArray, bg: Int): IntArray {
        val br = Color.red(bg)
        val bgc = Color.green(bg)
        val bb = Color.blue(bg)
        return IntArray(px.size) { i ->
            val p = px[i]
            val dr = ((p shr 16) and 0xFF) - br
            val dg = ((p shr 8) and 0xFF) - bgc
            val db = (p and 0xFF) - bb
            val d = sqrt((dr * dr + dg * dg + db * db).toFloat())
            var t = ((d - 38f) / 70f).coerceIn(0f, 1f)
            t = t * t * (3f - 2f * t)
            ((a(p) * t).toInt() shl 24) or 0xFFFFFF
        }
    }

    private fun coverage(px: IntArray): Long {
        var s = 0L
        for (p in px) s += a(p)
        return s
    }

    private fun process(b: Bitmap): Bitmap? {
        val w = b.width
        val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        var transparent = 0
        for (p in px) if (a(p) < 40) transparent++

        val out: IntArray? = if (transparent > px.size * 0.12f) {
            // iconita cu fundal transparent
            val opaque = px.indices.filter { a(px[it]) >= 200 }.toIntArray()
            if (opaque.isEmpty()) return null
            val mask = IntArray(px.size) { i -> (a(px[i]) shl 24) or 0xFFFFFF }
            val (bg, share) = dominant(px, opaque)
            if (share >= 0.5f) {
                // forma plina cu detalii in interior (ex. litera pe un cerc): pastram detaliile
                val keyed = key(px, bg)
                val cov = coverage(keyed)
                val orig = coverage(px)
                if (cov > orig * 0.06 && cov < orig * 0.85) keyed else mask
            } else {
                mask
            }
        } else {
            // imagine opaca: fundalul = culoarea de pe margini
            val border = ArrayList<Int>()
            for (x in 0 until w) {
                border.add(x)
                border.add(x + w)
                border.add((h - 1) * w + x)
                border.add((h - 2) * w + x)
            }
            for (y in 0 until h) {
                border.add(y * w)
                border.add(y * w + 1)
                border.add(y * w + w - 1)
                border.add(y * w + w - 2)
            }
            val (bg, share) = dominant(px, border.toIntArray())
            if (share < 0.6f) {
                null // poza sau degrade pe margini: nu se poate decupa curat
            } else {
                val keyed = key(px, bg)
                val cov = coverage(keyed).toFloat() / (255f * px.size)
                if (cov < 0.01f || cov > 0.6f) null else keyed
            }
        }
        out ?: return null
        return trim(Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888))
    }

    private fun trim(b: Bitmap): Bitmap? {
        val w = b.width
        val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        var l = w
        var t = h
        var r = -1
        var bo = -1
        for (y in 0 until h) for (x in 0 until w) {
            if (a(px[y * w + x]) > 24) {
                l = min(l, x)
                r = max(r, x)
                t = min(t, y)
                bo = max(bo, y)
            }
        }
        if (r < l || bo < t) return null
        if (r - l < 6 || bo - t < 6) return null
        return Bitmap.createBitmap(b, l, t, r - l + 1, bo - t + 1)
    }

    /** Adauga o umbra fina sub logo, ca sa ramana lizibil si peste fundaluri deschise. */
    private fun finish(g: Bitmap): Bitmap {
        val padPx = max(6, (max(g.width, g.height) * 0.06f).toInt())
        val out = Bitmap.createBitmap(g.width + padPx * 2, g.height + padPx * 2, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val sh = Paint(Paint.ANTI_ALIAS_FLAG)
        sh.maskFilter = BlurMaskFilter(padPx * 0.7f, BlurMaskFilter.Blur.NORMAL)
        sh.color = Color.argb(90, 0, 0, 0)
        val alpha = g.extractAlpha()
        c.drawBitmap(alpha, padPx.toFloat(), padPx + padPx * 0.25f, sh)
        c.drawBitmap(g, padPx.toFloat(), padPx.toFloat(), null)
        return out
    }
}
