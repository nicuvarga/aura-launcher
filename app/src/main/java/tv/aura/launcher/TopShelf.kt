package tv.aura.launcher

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** Un card din rândul de sus: imagine lata, titlu si ce se deschide la apasare. */
class ShelfItem(val title: String, val image: String?, val logo: String?, val open: Intent)

/**
 * Surse de continut pentru rândul de sus, per aplicatie.
 * Rândurile pe care aplicatiile le publica pentru ecranul Android TV nu pot fi citite de un
 * launcher instalat de utilizator, asa ca luam continutul din surse publice ale aplicatiilor.
 */
object ShelfProviders {
    private val cache = HashMap<String, Pair<Long, List<ShelfItem>>>()
    private const val TTL = 30 * 60_000L

    fun supports(pkg: String): Boolean = pkg.contains("stremio", ignoreCase = true)

    /** Ruleaza pe un fir de fundal. */
    fun load(ctx: Context, pkg: String): List<ShelfItem> {
        cache[pkg]?.let { if (System.currentTimeMillis() - it.first < TTL) return it.second }
        val items = when {
            pkg.contains("stremio", ignoreCase = true) -> stremio(ctx, pkg)
            else -> emptyList()
        }
        if (items.isNotEmpty()) cache[pkg] = Pair(System.currentTimeMillis(), items)
        return items
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 8000
        c.setRequestProperty("User-Agent", "AuraLauncher")
        try {
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    /** Titlurile populare din catalogul public Stremio (Cinemeta): filme si seriale, alternant. */
    private fun stremio(ctx: Context, pkg: String): List<ShelfItem> {
        val launch = ctx.packageManager.getLeanbackLaunchIntentForPackage(pkg)
            ?: ctx.packageManager.getLaunchIntentForPackage(pkg)
            ?: return emptyList()
        fun catalog(type: String): List<ShelfItem> {
            val metas = JSONObject(get("https://v3-cinemeta.strem.io/catalog/$type/top.json")).optJSONArray("metas")
                ?: return emptyList()
            val out = ArrayList<ShelfItem>()
            for (i in 0 until minOf(metas.length(), 12)) {
                val m = metas.optJSONObject(i) ?: continue
                val id = m.optString("id")
                val name = m.optString("name")
                if (id.isEmpty() || name.isEmpty()) continue
                val deep = Intent(Intent.ACTION_VIEW, Uri.parse("stremio:///detail/$type/$id/$id"))
                    .setPackage(pkg)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val open = if (deep.resolveActivity(ctx.packageManager) != null) deep
                else Intent(launch).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val bg = m.optString("background").ifEmpty { m.optString("poster") }.ifEmpty { null }
                val logo = m.optString("logo").ifEmpty { null }
                out.add(ShelfItem(name, bg, logo, open))
            }
            return out
        }
        val movies = try { catalog("movie") } catch (e: Exception) { emptyList() }
        val series = try { catalog("series") } catch (e: Exception) { emptyList() }
        val mixed = ArrayList<ShelfItem>()
        for (i in 0 until maxOf(movies.size, series.size)) {
            if (i < movies.size) mixed.add(movies[i])
            if (i < series.size) mixed.add(series[i])
        }
        return mixed
    }
}

/** Incarcator de imagini simplu, cu cache in memorie si micsorare la marimea cardului. */
object ShelfImages {
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())
    private val cache = object : LruCache<String, Bitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun load(url: String, maxW: Int, target: ImageView) {
        target.tag = url
        cache.get(url)?.let {
            target.setImageBitmap(it)
            return
        }
        target.setImageDrawable(null)
        pool.execute {
            val bmp = try {
                val bytes = URL(url).openStream().use { it.readBytes() }
                val o = BitmapFactory.Options()
                o.inJustDecodeBounds = true
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
                var sample = 1
                while (o.outWidth / (sample * 2) >= maxW) sample *= 2
                val o2 = BitmapFactory.Options()
                o2.inSampleSize = sample
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o2)
            } catch (t: Throwable) {
                null
            }
            if (bmp != null) cache.put(url, bmp)
            main.post {
                if (target.tag == url && bmp != null) {
                    target.alpha = 0f
                    target.setImageBitmap(bmp)
                    target.animate().alpha(1f).setDuration(260).start()
                }
            }
        }
    }
}

/**
 * Rândul de sus (ca "Top Shelf" de pe Apple TV): ceasul, iar dedesubt continutul aplicatiei
 * selectate in dock. Cand aplicatia nu are continut, arata logo-ul ei mare.
 */
class TopShelfView(ctx: Context, private val dp: (Int) -> Int, private val cardW: Int) : LinearLayout(ctx) {

    private val title = TextView(ctx)
    private val list = RecyclerView(ctx)
    private val hero = FrameLayout(ctx)
    private val heroGlyph = ImageView(ctx)
    private val heroName = TextView(ctx)
    private val adapter = ShelfAdapter()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var currentPkg: String? = null
    private var items: List<ShelfItem> = emptyList()
    private val shelfH: Int

    init {
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(dp(9), dp(22), 0, dp(14))

        val top = LinearLayout(ctx)
        top.orientation = HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        val clock = TextClock(ctx)
        clock.format24Hour = "HH:mm"
        clock.format12Hour = "HH:mm"
        clock.textSize = 30f
        clock.setTextColor(Color.WHITE)
        clock.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        top.addView(clock)
        val date = TextClock(ctx)
        date.format24Hour = "  EEEE, d MMMM"
        date.format12Hour = "  EEEE, d MMMM"
        date.textSize = 14f
        date.setTextColor(Color.argb(190, 255, 255, 255))
        top.addView(date)
        addView(top)

        title.textSize = 13f
        title.letterSpacing = 0.08f
        title.setTextColor(Color.argb(170, 255, 255, 255))
        title.setPadding(0, dp(14), 0, dp(8))
        addView(title)

        // cardurile sunt mai mari decat placile din dock: 1,6 x latimea unei placi
        val w = (cardW * 1.6f).toInt()
        shelfH = w * 9 / 16 + dp(30)

        list.layoutManager = LinearLayoutManager(ctx, RecyclerView.HORIZONTAL, false)
        list.clipChildren = false
        list.clipToPadding = false
        list.overScrollMode = View.OVER_SCROLL_NEVER
        list.itemAnimator = null
        list.adapter = adapter
        list.visibility = GONE
        addView(list, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, shelfH))

        heroGlyph.scaleType = ImageView.ScaleType.FIT_START
        heroGlyph.alpha = 0.9f
        hero.addView(heroGlyph, FrameLayout.LayoutParams(dp(300), dp(90), Gravity.BOTTOM or Gravity.START))
        heroName.textSize = 34f
        heroName.setTextColor(Color.WHITE)
        heroName.typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        hero.addView(heroName, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
        addView(hero, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, shelfH))
    }

    /** Apelat cand se selecteaza o aplicatie din dock. */
    fun show(app: AppEntry) {
        if (app.pkg == currentPkg) return
        currentPkg = app.pkg
        title.text = app.label.uppercase()
        showHero(app)
        if (!ShelfProviders.supports(app.pkg)) return
        val pkg = app.pkg
        worker.execute {
            val loaded = try { ShelfProviders.load(context, pkg) } catch (t: Throwable) { emptyList() }
            main.post {
                if (currentPkg != pkg || loaded.isEmpty()) return@post
                items = loaded
                adapter.notifyDataSetChanged()
                list.scrollToPosition(0)
                title.text = app.label.uppercase() + "  ·  POPULARE ACUM"
                hero.animate().alpha(0f).setDuration(160).withEndAction { hero.visibility = GONE }.start()
                list.visibility = VISIBLE
                list.alpha = 0f
                list.translationY = dp(10).toFloat()
                list.animate().alpha(1f).translationY(0f).setDuration(320)
                    .setInterpolator(PathInterpolator(0.23f, 1f, 0.32f, 1f)).start()
            }
        }
    }

    private fun showHero(app: AppEntry) {
        list.animate().cancel()
        list.visibility = GONE
        items = emptyList()
        adapter.notifyDataSetChanged()
        hero.visibility = VISIBLE
        val g = app.glyph
        if (g != null && !app.synthetic) {
            heroGlyph.setImageBitmap(g)
            heroGlyph.visibility = VISIBLE
            heroName.visibility = GONE
        } else {
            heroGlyph.visibility = GONE
            heroName.text = app.label
            heroName.visibility = VISIBLE
        }
        hero.alpha = 0f
        hero.animate().alpha(1f).setDuration(260).start()
    }

    private inner class CardVH(val box: FrameLayout, val img: ImageView, val name: TextView, val logo: ImageView) :
        RecyclerView.ViewHolder(box)

    private inner class ShelfAdapter : RecyclerView.Adapter<CardVH>() {
        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardVH {
            val ctx = parent.context
            val w = (cardW * 1.6f).toInt()
            val h = w * 9 / 16
            val radius = dp(16).toFloat()

            val img = ImageView(ctx)
            img.scaleType = ImageView.ScaleType.CENTER_CROP
            val shade = View(ctx)
            shade.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, Color.argb(190, 0, 0, 0))
            )
            val logo = ImageView(ctx)
            logo.scaleType = ImageView.ScaleType.FIT_START
            val name = TextView(ctx)
            name.textSize = 15f
            name.setTextColor(Color.WHITE)
            name.maxLines = 1
            name.ellipsize = TextUtils.TruncateAt.END
            val ring = GradientDrawable()
            ring.cornerRadius = radius
            ring.setStroke(dp(2), Color.WHITE)

            val card = FrameLayout(ctx)
            card.setBackgroundColor(Color.argb(60, 255, 255, 255))
            card.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radius)
                }
            }
            card.clipToOutline = true
            card.addView(img, FrameLayout.LayoutParams(w, h))
            card.addView(shade, FrameLayout.LayoutParams(w, h))
            card.addView(logo, FrameLayout.LayoutParams((w * 0.55f).toInt(), h / 4, Gravity.BOTTOM or Gravity.START).apply {
                leftMargin = dp(14); bottomMargin = dp(12)
            })
            card.addView(name, FrameLayout.LayoutParams(w - dp(28), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
                leftMargin = dp(14); bottomMargin = dp(12)
            })

            val box = FrameLayout(ctx)
            box.isFocusable = true
            box.clipChildren = false
            box.setPadding(dp(9), dp(10), dp(9), dp(10))
            box.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            box.addView(card, FrameLayout.LayoutParams(w, h))

            val vh = CardVH(box, img, name, logo)
            box.setOnFocusChangeListener { _, has ->
                card.foreground = if (has) ring else null
                card.animate().scaleX(if (has) 1.08f else 1f).scaleY(if (has) 1.08f else 1f)
                    .translationZ(if (has) dp(16).toFloat() else 0f)
                    .setDuration(if (has) 260 else 200)
                    .setInterpolator(if (has) PathInterpolator(0.25f, 1.25f, 0.4f, 1f) else PathInterpolator(0.23f, 1f, 0.32f, 1f))
                    .start()
            }
            box.setOnClickListener {
                val p = vh.bindingAdapterPosition
                if (p in items.indices) {
                    try {
                        context.startActivity(items[p].open)
                    } catch (e: Exception) {
                    }
                }
            }
            return vh
        }

        override fun onBindViewHolder(holder: CardVH, position: Int) {
            val it = items[position]
            val w = (cardW * 1.6f).toInt()
            holder.name.text = it.title
            if (it.image != null) ShelfImages.load(it.image, w, holder.img) else holder.img.setImageDrawable(null)
            if (it.logo != null) {
                holder.name.visibility = View.INVISIBLE
                holder.logo.visibility = View.VISIBLE
                ShelfImages.load(it.logo, w / 2, holder.logo)
            } else {
                holder.logo.visibility = View.GONE
                holder.name.visibility = View.VISIBLE
            }
        }
    }
}
