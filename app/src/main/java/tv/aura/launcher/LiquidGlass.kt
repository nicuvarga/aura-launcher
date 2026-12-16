package tv.aura.launcher

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.Choreographer
import android.view.View
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

/**
 * Liquid glass pentru Android TV, dupa modelul optic din skill-ul liquid-glass-web:
 * sticla nu doar blureaza, ci ÎNDOAIE fundalul. Fundalul e al nostru (poze, video, aurora),
 * deci il copiem la rezolutie mica ("backdrop copy") si fiecare placa il redeseneaza
 * printr-o lentila: plata in centru, cu refractie puternica pe margine, franja de culoare
 * la focus, reflexie directionala (lumina din stanga-sus) si o nuanta pentru contrast.
 */

/** Optica lentilei: profilul suprafetei, refractia, distanta semnata si normala. */
object GlassOptics {
    private val tables = HashMap<String, FloatArray>()

    /** Cat de mult se indoaie lumina la adancimea s in banda curbata (0 = margine, 1 = centru plat). */
    fun profile(curvature: Float, ior: Float): FloatArray {
        val key = "$curvature|$ior"
        tables[key]?.let { return it }
        val n = 256
        val t = FloatArray(n + 1)
        var mx = 0f
        for (i in 0..n) {
            val s = min(i.toFloat() / n, 1f - 1e-6f)
            val a = (1f - s).pow(curvature)
            val slope = (1f - s).pow(curvature - 1f) * max(1f - a, 1e-9f).pow(1f / curvature - 1f)
            val theta = atan(slope)
            val refracted = asin(sin(theta) / ior)
            val bend = tan(theta - refracted)
            t[i] = bend
            if (bend > mx) mx = bend
        }
        for (i in 0..n) t[i] /= if (mx > 0f) mx else 1f
        t[n] = 0f
        tables[key] = t
        return t
    }

    /**
     * Pentru punctul (x, y) dintr-un dreptunghi rotunjit w x h cu raza r:
     * out[0] = distanta semnata (negativa inauntru), out[1], out[2] = normala spre exterior.
     */
    fun sdf(x: Float, y: Float, w: Float, h: Float, r: Float, out: FloatArray) {
        val hw = w / 2f
        val hh = h / 2f
        val px = x - hw
        val py = y - hh
        val sx = if (px < 0f) -1f else 1f
        val sy = if (py < 0f) -1f else 1f
        val qx = kotlin.math.abs(px) - (hw - r)
        val qy = kotlin.math.abs(py) - (hh - r)
        val ox = max(qx, 0f)
        val oy = max(qy, 0f)
        val corner = hypot(ox, oy)
        out[0] = corner + min(max(qx, qy), 0f) - r
        if (qx > 0f && qy > 0f && corner > 0f) {
            out[1] = sx * ox / corner
            out[2] = sy * oy / corner
        } else if (qx > qy) {
            out[1] = sx
            out[2] = 0f
        } else {
            out[1] = 0f
            out[2] = sy
        }
    }

    /** Masca reflexiei de pe margine: linie clara + stralucire, mai puternica spre lumina. */
    fun highlight(w: Int, h: Int, r: Float, rimWidth: Float, lightAngleDeg: Float): Bitmap {
        val bmp = Bitmap.createBitmap(max(1, w), max(1, h), Bitmap.Config.ARGB_8888)
        val px = IntArray(bmp.width * bmp.height)
        val ang = (lightAngleDeg * PI / 180.0).toFloat()
        val lx = cos(ang)
        val ly = sin(ang)
        val o = FloatArray(3)
        for (j in 0 until bmp.height) for (i in 0 until bmp.width) {
            sdf(i + 0.5f, j + 0.5f, w.toFloat(), h.toFloat(), r, o)
            val d = o[0]
            val cover = (0.5f - d).coerceIn(0f, 1f)
            if (cover <= 0f) continue
            val inset = max(0f, -d)
            val crisp = max(0f, 1f - inset / rimWidth)
            val glow = max(0f, 1f - inset / (rimWidth * 5f))
            val rim = crisp * crisp + 0.3f * glow * glow
            val facing = o[1] * lx + o[2] * ly
            val shade = 0.12f + 0.88f * (if (facing > 0f) facing else -0.4f * facing)
            val a = (min(1f, rim * shade) * cover * 255f).roundToInt()
            if (a > 0) px[j * bmp.width + i] = (a shl 24) or 0xFFFFFF
        }
        bmp.setPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        return bmp
    }
}

/**
 * Un strat din spatele sticlei, in coordonatele ferestrei.
 * bitmap: imagine refractata direct (rezolutie completa, sincronizata cu ecranul);
 * drawable: fundal simplu (culoare, degrade) desenat ca atare; amandoua null = copia (video/aurora).
 */
class GlassOp(val bitmap: Bitmap?, val drawable: Drawable?, val matrix: Matrix, val alpha: Float) {
    val isCopy: Boolean get() = bitmap == null && drawable == null
}

/**
 * Ce se afla in spatele sticlei, ca pe web (backdrop-filter): sticla citeste DIRECT imaginile
 * de pe ecran (pozele de fundal, imaginile titlurilor), cu pozitia lor din cadrul curent, la
 * rezolutie completa. Inainte citea o copie mica, refacuta o data la 2 cadre: neclara si
 * ramasa in urma, deci marginea de refractie "sarea" la redesenare.
 * Doar ce nu e imagine (video, aurora) trece printr-o copie mica.
 */
class GlassBackdrop(private val bg: BackgroundView) : Choreographer.FrameCallback {
    companion object {
        const val DOWNSCALE = 4
    }

    /** Straturile din spate pentru cadrul curent, de jos in sus. */
    var ops: List<GlassOp> = emptyList()
        private set

    /** Copia mica pentru video si aurora, si maparea ei in fereastra. */
    var copy: Bitmap? = null
        private set
    val copyMatrix = Matrix()

    /** Straturi in plus peste fundal (pagina imersiva), ca sticla sa refracte ce e chiar in spate. */
    var extraLayers: List<View> = emptyList()

    /** Apelat cand s-a schimbat ceva in spate, ca placile vizibile sa se redeseneze. */
    var onUpdated: (() -> Unit)? = null

    private var copyCanvas: Canvas? = null
    private var running = false
    private var frame = 0
    private var lastSig = 0L
    private val videoPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val layerPaint = Paint()
    private var videoFrame: Bitmap? = null
    private val loc = IntArray(2)
    private val videoDst = RectF()
    private val values = FloatArray(9)
    private val copyLayers = ArrayList<Pair<View, Matrix>>()

    fun start() {
        if (running) return
        running = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    fun stop() {
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        frame++
        try {
            val list = ArrayList<GlassOp>()
            copyLayers.clear()
            for (layer in bg.layersForGlass() + extraLayers) {
                val base = Matrix()
                (layer.parent as? View)?.let {
                    it.getLocationInWindow(loc)
                    base.setTranslate(loc[0].toFloat(), loc[1].toFloat())
                }
                collect(layer, base, 1f, list)
            }
            ops = list
            var changed = false
            val sig = signature(list)
            val moved = sig != lastSig
            if (moved) {
                lastSig = sig
                changed = true
            }
            if (copyLayers.isNotEmpty()) {
                // copia se reface doar cand video/aurora chiar se misca (sau s-a mutat ceva)
                val animated = copyLayers.any { (v, _) ->
                    v is android.view.TextureView || (v as? AuroraView)?.running == true
                }
                if ((copy == null || moved || (animated && frame % 2 == 0)) && captureCopy()) changed = true
            }
            // nimic nu se misca in spate: sticla nu se redeseneaza deloc
            if (changed) onUpdated?.invoke()
        } catch (t: Throwable) {
            // o greseala aici nu trebuie sa opreasca launcher-ul
        }
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun signature(list: List<GlassOp>): Long {
        var h = list.size.toLong()
        for (op in list) {
            h = h * 31 + System.identityHashCode(op.bitmap ?: op.drawable)
            h = h * 31 + (op.alpha * 1000f).toInt()
            op.matrix.getValues(values)
            for (v in values) h = h * 31 + (v * 64f).toInt()
        }
        return h
    }

    /** Parcurge stratul ca la desenare (ordinea copiilor dupa Z), fara sa apeleze View.draw(). */
    private fun collect(v: View, parentM: Matrix, parentA: Float, out: MutableList<GlassOp>) {
        if (v.visibility != View.VISIBLE) return
        val a = parentA * v.alpha
        if (a <= 0.01f) return
        val m = Matrix(parentM)
        m.preTranslate(v.left.toFloat(), v.top.toFloat())
        if (!v.matrix.isIdentity) m.preConcat(v.matrix)
        when (v) {
            is AuroraView, is android.view.TextureView -> {
                copyLayers.add(Pair(v, m))
                if (out.lastOrNull()?.isCopy != true) out.add(GlassOp(null, null, Matrix(), 1f))
            }
            is android.widget.TextView -> {} // textul nu conteaza pentru refractie
            else -> {
                v.background?.let { addDrawable(it, m, a, out) }
                if (v is android.widget.ImageView) {
                    val d = v.drawable
                    if (d != null && !d.bounds.isEmpty) {
                        val dm = Matrix(m)
                        dm.preTranslate(v.paddingLeft.toFloat(), v.paddingTop.toFloat())
                        dm.preConcat(v.imageMatrix)
                        addDrawable(d, dm, a, out)
                    }
                } else if (v is android.view.ViewGroup) {
                    val kids = ArrayList<View>(v.childCount)
                    for (i in 0 until v.childCount) kids.add(v.getChildAt(i))
                    kids.sortBy { it.z } // la fel ca la desenare: Z mai mare = deasupra
                    for (k in kids) collect(k, m, a, out)
                }
            }
        }
    }

    private fun addDrawable(d: Drawable, m: Matrix, a: Float, out: MutableList<GlassOp>) {
        val b = d.bounds
        if (b.isEmpty) return
        val bmp = (d as? android.graphics.drawable.BitmapDrawable)?.bitmap
        if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
            val bm = Matrix(m)
            bm.preTranslate(b.left.toFloat(), b.top.toFloat())
            bm.preScale(b.width().toFloat() / bmp.width, b.height().toFloat() / bmp.height)
            out.add(GlassOp(bmp, null, bm, a))
        } else {
            out.add(GlassOp(null, d, m, a))
        }
    }

    /** Copia mica, doar pentru video si aurora (nu sunt imagini pe care sa le citim direct). */
    private fun captureCopy(): Boolean {
        val root = bg.rootView
        val w = root.width
        val h = root.height
        if (w <= 0 || h <= 0) return false
        // video inca nepregatit: pastram copia veche, altfel sticla clipeste negru
        for ((v, _) in copyLayers) if (v is android.view.TextureView && !v.isAvailable) return false
        val bw = max(1, w / DOWNSCALE)
        val bh = max(1, h / DOWNSCALE)
        var b = copy
        if (b == null || b.width != bw || b.height != bh) {
            b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            copy = b
            copyCanvas = Canvas(b)
        }
        val s = bw.toFloat() / w
        copyMatrix.setScale(1f / s, 1f / s)
        val c = copyCanvas ?: return false
        c.drawColor(Color.BLACK, PorterDuff.Mode.SRC)
        for ((v, m) in copyLayers) {
            val saved = c.save()
            c.scale(s, s)
            c.concat(m)
            val alpha = (v.alpha * 255f).roundToInt()
            if (v is android.view.TextureView) {
                var f = videoFrame
                if (f == null || f.width != bw || f.height != bh) {
                    f = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                    videoFrame = f
                }
                v.getBitmap(f)
                videoPaint.alpha = alpha
                // getBitmap() da cadrul fara decupajul (setTransform) folosit pe ecran: il aplicam aici
                c.concat(v.getTransform(null))
                videoDst.set(0f, 0f, v.width.toFloat(), v.height.toFloat())
                c.drawBitmap(f, null, videoDst, videoPaint)
            } else {
                if (alpha < 252) {
                    layerPaint.alpha = alpha
                    c.saveLayer(0f, 0f, v.width.toFloat(), v.height.toFloat(), layerPaint)
                }
                v.draw(c) // aurora se redeseneaza oricum la fiecare cadru
            }
            c.restoreToCount(saved)
        }
        return true
    }
}

/** Parametrii optici (valorile de pornire din skill, convertite in dp). */
class GlassOpticsParams(
    val refraction: Float,
    val bezel: Float,
    val curvature: Float = 4f,
    val ior: Float = 1.5f,
    val chroma: Float,
    val specular: Float,
    val specularWidth: Float,
    val lightAngle: Float = -120f,
    val tint: Int,
    /** Reflexia lucioasa de pe jumatatea de sus (sticla curbata); 0 = fara. */
    val gloss: Float = 0f,
    /** Fals = sticla limpede fara copia fundalului (butoane peste alt panou de sticla). */
    val refract: Boolean = true
)

/**
 * Deseneaza o suprafata de sticla intr-un dreptunghi oarecare al unui canvas.
 * Folosit de placile aplicatiilor si de dock.
 */
class LiquidGlassPainter(private val density: Float) {
    companion object {
        private const val NX = 24
        private const val NY = 16
    }

    private val verts = FloatArray(NX * NY * 2)
    private val texs = FloatArray(NX * NY * 2)
    private val offs = FloatArray(NX * NY * 2) // deplasarea spre interior, in px locali, pentru refractie 1
    private val fade = IntArray(NX * NY) // cat de vizibila e copia refractata in fiecare varf (0 in centru)
    private val indices: ShortArray = ShortArray((NX - 1) * (NY - 1) * 6).also { idx ->
        var k = 0
        for (j in 0 until NY - 1) for (i in 0 until NX - 1) {
            val a = (j * NX + i).toShort()
            val b = (j * NX + i + 1).toShort()
            val c = ((j + 1) * NX + i).toShort()
            val d = ((j + 1) * NX + i + 1).toShort()
            idx[k++] = a; idx[k++] = b; idx[k++] = c
            idx[k++] = b; idx[k++] = d; idx[k++] = c
        }
    }
    private var meshKey = ""

    private val glass = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fadeMask = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private val tint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shine = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fallback = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glossPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val ringRect = RectF()
    private val clip = Path()
    private var highlight: Bitmap? = null
    private var highlightKey = ""

    /**
     * rect: unde se deseneaza, in coordonatele canvas-ului.
     * screenX/screenY/screenScale: unde ajunge coltul rect-ului in fereastra si cat e marit
     * (ca sa stim ce bucata din fundal se afla in spate).
     */
    fun draw(
        c: Canvas,
        rect: RectF,
        radius: Float,
        p: GlassOpticsParams,
        backdrop: GlassBackdrop?,
        screenX: Float,
        screenY: Float,
        screenScale: Float,
        focus: Float
    ) {
        val w = rect.width()
        val h = rect.height()
        if (w < 2f || h < 2f) return
        val r = min(radius, min(w, h) / 2f)
        clip.reset()
        clip.addRoundRect(rect, r, r, Path.Direction.CW)

        val ops = if (p.refract) backdrop?.ops else null
        val canRefract = !ops.isNullOrEmpty() && Build.VERSION.SDK_INT >= 29
        if (canRefract && ops != null) {
            buildMesh(w, h, r, p)
            val refr = p.refraction * density
            fillVerts(rect, w, h)
            fillTexs(refr, screenX, screenY, screenScale, rect)

            // Refractia pe banda de la margine, care se stinge lin spre centru; in centru sticla
            // e transparenta. Straturile din spate se compun intr-un strat separat, apoi trecerea
            // spre centru se aplica o singura data (fara margini inchise la culoare).
            c.save()
            c.clipPath(clip)
            val layer = c.saveLayer(rect, null)
            for (op in ops) {
                val bmp = if (op.isCopy) backdrop!!.copy else op.bitmap
                if (bmp != null) {
                    if (bmp.isRecycled) continue
                    val sh = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                    sh.setLocalMatrix(if (op.isCopy) backdrop!!.copyMatrix else op.matrix)
                    glass.shader = sh
                    glass.alpha = (op.alpha * 255f).roundToInt().coerceIn(0, 255)
                    // texs sunt in coordonatele ferestrei; shader-ul duce imaginea acolo
                    c.drawVertices(
                        Canvas.VertexMode.TRIANGLES, verts.size, verts, 0, texs, 0,
                        null, 0, indices, 0, indices.size, glass
                    )
                } else {
                    val d = op.drawable ?: continue
                    val saved = c.save()
                    // din fereastra in coordonatele canvas-ului placii
                    c.translate(rect.left, rect.top)
                    c.scale(1f / screenScale, 1f / screenScale)
                    c.translate(-screenX, -screenY)
                    c.concat(op.matrix)
                    if (op.alpha < 0.99f) {
                        val b = d.bounds
                        c.saveLayerAlpha(
                            b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(),
                            (op.alpha * 255f).roundToInt()
                        )
                    }
                    d.draw(c)
                    c.restoreToCount(saved)
                }
            }
            c.drawVertices(
                Canvas.VertexMode.TRIANGLES, verts.size, verts, 0, null, 0,
                fade, 0, indices, 0, indices.size, fadeMask
            )
            c.restoreToCount(layer)
            c.restore()
        } else if (p.refract) {
            // fara copie a fundalului (sau Android vechi): sticla fumurie simpla
            fallback.color = Color.argb(30, 255, 255, 255)
            c.drawPath(clip, fallback)
        }

        // 2. nuanta foarte usoara (ca pe liquidglass.dev), ca sticla sa ramana transparenta
        if (Color.alpha(p.tint) > 0) {
            tint.color = p.tint
            c.drawPath(clip, tint)
        }

        // 3. luciul suprafetei curbate: lumina pe jumatatea de sus, care se stinge spre mijloc
        if (p.gloss > 0.001f) {
            val ga = (255f * min(1f, p.gloss)).roundToInt()
            glossPaint.shader = LinearGradient(
                0f, rect.top, 0f, rect.top + h * 0.55f,
                Color.argb(ga, 255, 255, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP
            )
            c.drawPath(clip, glossPaint)
        }


        // 4. reflexia de pe margine, directionala
        val hw = w.roundToInt()
        val hh = h.roundToInt()
        val key = "$hw|$hh|$r|${p.specularWidth}|${p.lightAngle}"
        if (highlight == null || key != highlightKey) {
            highlight = GlassOptics.highlight(hw, hh, r, p.specularWidth * density, p.lightAngle)
            highlightKey = key
        }
        shine.alpha = (255f * min(1f, p.specular * (1f + 0.6f * focus))).roundToInt()
        c.drawBitmap(highlight!!, rect.left, rect.top, shine)

        // 5. la selectie: contur alb clar, ca placa sa iasa in evidenta
        if (focus > 0.01f) {
            ring.strokeWidth = 2.5f * density
            ring.color = Color.argb((235 * focus).roundToInt(), 255, 255, 255)
            val inset = ring.strokeWidth / 2f
            ringRect.set(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset)
            c.drawRoundRect(ringRect, r - inset, r - inset, ring)
        }
    }

    /** Grila densa langa margine (acolo se indoaie lumina), rara in centru. */
    private fun gridPos(t: Float): Float = (0.5f - 0.5f * cos(PI.toFloat() * t))

    private fun buildMesh(w: Float, h: Float, r: Float, p: GlassOpticsParams) {
        val key = "$w|$h|$r|${p.bezel}|${p.curvature}|${p.ior}"
        if (key == meshKey) return
        meshKey = key
        val table = GlassOptics.profile(p.curvature, p.ior)
        val n = table.size - 1
        // Lentila doar pe muchie (cel mult ~10dp), ca la o sticla reala. O banda lata (un sfert
        // din placa) arata pe fundaluri uniforme ca un dreptunghi in interiorul placii.
        // pe elemente mici (butoane) cel mult 15% din inaltime, ca mijlocul sa ramana limpede
        val band = max(0.5f, min(min(p.bezel * min(w, h) / 2f, 10f * density), 0.15f * min(w, h)))
        val o = FloatArray(3)
        for (j in 0 until NY) for (i in 0 until NX) {
            val x = gridPos(i / (NX - 1f)) * w
            val y = gridPos(j / (NY - 1f)) * h
            GlassOptics.sdf(x, y, w, h, r, o)
            val inset = max(0f, -o[0])
            val sDepth = inset / band
            val m = if (sDepth >= 1f) 0f else table[min(n, (sDepth * n).roundToInt())]
            val k = (j * NX + i) * 2
            // lentila convexa: pe margine citeste de mai spre interior (normala spre interior = -n)
            offs[k] = -o[1] * m
            offs[k + 1] = -o[2] * m
            // plin pe margine, apoi se stinge lin pana la centrul plat
            val t = ((sDepth - 0.35f) / 0.65f).coerceIn(0f, 1f)
            val a = 1f - t * t * (3f - 2f * t)
            fade[j * NX + i] = Color.argb((a * 255f).roundToInt(), 255, 255, 255)
        }
    }

    private fun fillVerts(rect: RectF, w: Float, h: Float) {
        for (j in 0 until NY) for (i in 0 until NX) {
            val k = (j * NX + i) * 2
            verts[k] = rect.left + gridPos(i / (NX - 1f)) * w
            verts[k + 1] = rect.top + gridPos(j / (NY - 1f)) * h
        }
    }

    /** Unde citeste fiecare varf, in coordonatele ferestrei (cu deplasarea refractiei). */
    private fun fillTexs(refr: Float, sx: Float, sy: Float, ss: Float, rect: RectF) {
        for (k in 0 until verts.size step 2) {
            val lx = verts[k] - rect.left + offs[k] * refr
            val ly = verts[k + 1] - rect.top + offs[k + 1] * refr
            texs[k] = sx + lx * ss
            texs[k + 1] = sy + ly * ss
        }
    }
}

/** Placa de sticla a unei aplicatii; stie unde se afla pe ecran ca sa refracte fundalul din spate. */
class GlassTileDrawable(
    private val radius: Float,
    density: Float,
    private val host: View? = null,
    private val backdrop: GlassBackdrop? = null,
    /** Optica proprie (butoane, panouri); implicit cea a placilor din dock. */
    private val opticsFor: ((Float) -> GlassOpticsParams)? = null
) : Drawable() {

    /** 0 = normal, 1 = selectat. */
    var focus = 0f
        set(v) {
            field = v
            invalidateSelf()
        }

    /** Pastrat pentru compatibilitate; lumina care traverseaza placa nu mai e folosita. */
    var sheen = -1f

    private val painter = LiquidGlassPainter(density)
    private val rect = RectF()
    private val loc = IntArray(2)

    // valorile suprafetei <lg-dock> de pe liquidglass.dev; la focus lentila se adanceste lin
    private fun optics(f: Float) = GlassOpticsParams(
        refraction = 18f + 14f * f,
        bezel = 0.5f + 0.2f * f,
        chroma = 0.1f + 0.1f * f,
        specular = 0.5f + 0.5f * f,
        specularWidth = 2f + 1.5f * f,
        tint = Color.argb((8 + 30 * f).roundToInt(), 255, 255, 255)
    )

    override fun draw(c: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        rect.set(b)
        var sx = 0f
        var sy = 0f
        var ss = 1f
        val v = host
        if (v != null) {
            v.getLocationInWindow(loc)
            ss = v.scaleX
            sx = loc[0] + b.left * ss
            sy = loc[1] + b.top * ss
        }
        painter.draw(c, rect, radius, opticsFor?.invoke(focus) ?: optics(focus), backdrop, sx, sy, ss, focus)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
