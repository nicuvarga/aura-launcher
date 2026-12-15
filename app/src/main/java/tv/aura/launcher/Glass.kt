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
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pictorul de "liquid glass": sticla limpede in mijloc (fundalul se vede clar),
 * lumina concentrata spre muchii ca la o lentila groasa, reflexii speculare
 * puternice pe coltul de sus-stanga si mai slabe pe cel de jos-dreapta,
 * plus o a doua muchie interioara fina (grosimea sticlei).
 */
class LiquidGlassPainter(private val density: Float) {

    private val tint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val lens = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        maskFilter = BlurMaskFilter(8f * density, BlurMaskFilter.Blur.NORMAL)
    }
    private val curve = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val clip = Path()
    private val r = RectF()

    private fun white(a: Float) = Color.argb(a.toInt().coerceIn(0, 255), 255, 255, 255)

    /**
     * Sticla gata desenata intr-o imagine, refolosita de toate placile de aceeasi marime.
     * Blur-ul si gradientii sunt scumpi pe Shield; recalculati la fiecare cadru
     * al animatiei de focus produceau flicker la navigarea stanga/dreapta.
     */
    fun bitmap(w: Int, h: Int, radius: Float, focus: Float): Bitmap {
        val key = "$w:$h:$radius:$focus:$density"
        cache[key]?.let { return it }
        val bmp = Bitmap.createBitmap(max(1, w), max(1, h), Bitmap.Config.ARGB_8888)
        draw(Canvas(bmp), RectF(0f, 0f, w.toFloat(), h.toFloat()), radius, focus)
        if (cache.size > 16) cache.clear()
        cache[key] = bmp
        return bmp
    }

    companion object {
        private val cache = HashMap<String, Bitmap>()
    }

    /** focus: 0 = normal, 1 = selectat. */
    fun draw(c: Canvas, rect: RectF, radius: Float, focus: Float) {
        if (rect.isEmpty) return
        fun lerp(a: Float, b: Float) = a + (b - a) * focus
        val w = rect.width()
        val h = rect.height()
        val cx = rect.centerX()
        val cy = rect.centerY()

        // 0. nuanta abia perceptibila: sticla ramane limpede, logo-ul alb ramane lizibil
        tint.color = Color.argb(lerp(24f, 14f).toInt(), 6, 8, 16)
        c.drawRoundRect(rect, radius, radius, tint)

        clip.reset()
        clip.addRoundRect(rect, radius, radius, Path.Direction.CW)
        c.save()
        c.clipPath(clip)

        // 1. efectul de lentila: lumina refractata se aduna spre muchii, mijlocul ramane clar
        run {
            lens.strokeWidth = min(min(w, h) * 0.32f, 16f * density)
            lens.shader = sweep(cx, cy, w, h, lerp(120f, 170f), lerp(60f, 95f), lerp(26f, 44f))
            c.drawRoundRect(rect, radius, radius, lens)
        }

        // 2. curbura suprafetei: o reflexie fina doar pe marginea de sus
        curve.shader = LinearGradient(
            0f, rect.top, 0f, rect.top + min(h * 0.4f, 40f * density),
            white(lerp(26f, 40f)), Color.TRANSPARENT, Shader.TileMode.CLAMP
        )
        c.drawRect(rect, curve)
        c.restore()

        // 3. muchia speculara: foarte luminoasa sus-stanga, mai slaba jos-dreapta
        val sw = density * lerp(1.3f, 2f)
        rim.strokeWidth = sw
        rim.shader = sweep(cx, cy, w, h, lerp(235f, 255f), lerp(120f, 180f), lerp(34f, 70f))
        r.set(rect)
        r.inset(sw / 2f, sw / 2f)
        c.drawRoundRect(r, radius - sw / 2f, radius - sw / 2f, rim)

        // 4. a doua muchie, in interior: grosimea sticlei
        val iw = density * 0.9f
        val off = sw + density * 1.8f
        inner.strokeWidth = iw
        inner.shader = sweep(cx, cy, w, h, lerp(80f, 130f), lerp(30f, 55f), 0f)
        r.set(rect)
        r.inset(off, off)
        val ir = max(0f, radius - off)
        c.drawRoundRect(r, ir, ir, inner)
    }

    /**
     * Gradient circular in jurul placii: varf pe coltul de sus-stanga, muchia de sus
     * luminata, reflexie secundara pe coltul de jos-dreapta, laturile intunecate.
     * Unghiurile cresc in sensul acelor de ceas pornind de la dreapta (0 = dreapta, 0.25 = jos).
     */
    private fun sweep(cx: Float, cy: Float, w: Float, h: Float, peak: Float, top: Float, low: Float): SweepGradient {
        val a = (Math.toDegrees(atan2(h, w).toDouble()).toFloat() / 360f).coerceIn(0.03f, 0.22f)
        val pos = floatArrayOf(0f, a * 0.4f, a, a + 0.09f, 0.42f, 0.4f + a, 0.5f + a, 0.62f + a, 1f)
        val col = intArrayOf(
            white(low), white(low), white(peak * 0.6f), white(low), white(low),
            white(low), white(peak), white(top), white(low)
        )
        return SweepGradient(cx, cy, col, pos)
    }
}

/** Placa de "liquid glass" a unei aplicatii, cu o raza de lumina care traverseaza placa la focus. */
class GlassTileDrawable(private val radius: Float, density: Float) : Drawable() {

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

    private val painter = LiquidGlassPainter(density)
    private val rect = RectF()
    private val clip = Path()
    private val glint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val layer = Paint(Paint.FILTER_BITMAP_FLAG)

    private fun white(a: Float) = Color.argb(a.toInt().coerceIn(0, 255), 255, 255, 255)

    override fun draw(c: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        rect.set(b)
        // trecere lina intre sticla normala si cea selectata, ambele pregatite dinainte
        val f = focus.coerceIn(0f, 1f)
        val x0 = b.left.toFloat()
        val y0 = b.top.toFloat()
        if (f < 1f) {
            layer.alpha = ((1f - f) * 255f + 0.5f).toInt()
            c.drawBitmap(painter.bitmap(b.width(), b.height(), radius, 0f), x0, y0, layer)
        }
        if (f > 0f) {
            layer.alpha = (f * 255f + 0.5f).toInt()
            c.drawBitmap(painter.bitmap(b.width(), b.height(), radius, 1f), x0, y0, layer)
        }

        val s = sheen
        if (s in 0f..1f) {
            val w = rect.width()
            clip.reset()
            clip.addRoundRect(rect, radius, radius, Path.Direction.CW)
            c.save()
            c.clipPath(clip)
            val x = rect.left - w * 0.6f + (w * 2.2f) * s
            glint.shader = LinearGradient(
                x - w * 0.18f, rect.top, x + w * 0.18f, rect.bottom,
                intArrayOf(Color.TRANSPARENT, white(60f * (1f - s * 0.4f)), Color.TRANSPARENT),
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
