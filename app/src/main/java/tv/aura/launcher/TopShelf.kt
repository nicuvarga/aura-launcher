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
class ShelfItem(
    var title: String,
    var image: String?,
    var logo: String?,
    val open: Intent,
    val meta: String = "",
    var description: String = "",
    val imdbId: String = "",
    val kind: String = "",
    /** Imagine mare pentru pagina imersiva (TMDB, rezolutie originala). */
    var hero: String? = null
)

/**
 * Surse de continut pentru rândul de sus, per aplicatie.
 * Rândurile pe care aplicatiile le publica pentru ecranul Android TV nu pot fi citite de un
 * launcher instalat de utilizator, asa ca luam continutul din surse publice ale aplicatiilor.
 */
object ShelfProviders {
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, List<ShelfItem>>>()
    private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private const val TTL = 30 * 60_000L

    private val labels = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun supports(pkg: String): Boolean = kindOf(pkg) != null

    /** Eticheta randului pentru aplicatie (ex. „POPULARE ACUM"). */
    fun label(pkg: String): String = labels[pkg] ?: "POPULARE ACUM"

    private fun kindOf(pkg: String): String? = when {
        pkg.contains("stremio", true) -> "stremio"
        pkg == "com.plexapp.android" -> "plex"
        pkg.contains("smarttube", true) || pkg == "com.google.android.youtube.tv" -> "youtube"
        pkg.startsWith("com.mxtech.videoplayer") -> "local"
        pkg == "com.netflix.ninja" -> "tmdb:8"
        pkg == "com.disney.disneyplus" -> "tmdb:337"
        pkg.startsWith("com.amazon.amazonvideo.livingroom") -> "tmdb:119"
        pkg.contains("hbo", true) || pkg == "com.wbd.stream" -> "tmdb:1899"
        pkg.contains("skyshowtime", true) -> "tmdb:1773"
        pkg == "com.apple.atve.androidtv.appletv" -> "tmdb:350"
        else -> null
    }

    /** Ruleaza pe un fir de fundal. */
    fun load(ctx: Context, pkg: String): List<ShelfItem> = synchronized(locks.getOrPut(pkg) { Any() }) {
        loadLocked(ctx, pkg)
    }

    // aceeasi aplicatie se incarca o singura data deodata (preincarcare + selectie); aplicatii diferite, in paralel
    private fun loadLocked(ctx: Context, pkg: String): List<ShelfItem> {
        cache[pkg]?.let { if (System.currentTimeMillis() - it.first < TTL) return it.second }
        val kind = kindOf(pkg)
        val items = when {
            kind == "stremio" -> stremio(ctx, pkg).also { labels[pkg] = "POPULARE ACUM" }
            kind == "plex" -> plex(ctx, pkg)
            kind == "youtube" -> youtube(ctx, pkg).also { labels[pkg] = "ÎN TENDINȚE PE YOUTUBE" }
            kind == "local" -> localVideos(ctx, pkg).also { labels[pkg] = "VIDEOCLIPURI RECENTE" }
            kind != null && kind.startsWith("tmdb:") ->
                tmdbProvider(ctx, pkg, kind.removePrefix("tmdb:")).also { labels[pkg] = "POPULARE ÎN ROMÂNIA" }
            else -> emptyList()
        }
        if (items.isNotEmpty()) cache[pkg] = Pair(System.currentTimeMillis(), items)
        return items
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 6000
        c.readTimeout = 6000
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
                val bits = ArrayList<String>()
                m.optString("releaseInfo").takeIf { it.isNotEmpty() }?.let { bits.add(it) }
                m.optString("imdbRating").takeIf { it.isNotEmpty() }?.let { bits.add("IMDb $it") }
                m.optJSONArray("genres")?.let { g ->
                    val gs = (0 until minOf(g.length(), 3)).map { genreRo(g.optString(it)) }.filter { it.isNotEmpty() }
                    if (gs.isNotEmpty()) bits.add(gs.joinToString(", "))
                }
                bits.add(if (type == "movie") "Film" else "Serial")
                out.add(ShelfItem(name, bg, logo, open, bits.joinToString("  ·  "), m.optString("description"), id, type))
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
        localize(ctx, mixed)
        return mixed
    }

    /** Cheia TMDB e pusa pe Shield de scriptul de instalare (nu sta in codul public de pe GitHub). */
    private fun tmdbKey(ctx: Context): String? = try {
        java.io.File(ctx.getExternalFilesDir(null), "tmdb_key.txt").readText().trim().takeIf { it.length >= 16 }
    } catch (e: Exception) {
        null
    }

    /**
     * Descrieri in romana: intai textul oficial de pe TMDB (ro-RO);
     * unde TMDB nu are traducere romaneasca, traducere automata; altfel ramane originalul.
     */
    private fun localize(ctx: Context, items: List<ShelfItem>) {
        val key = tmdbKey(ctx)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
        try {
            val jobs = items.map { item ->
                pool.submit {
                    var ro: String? = null
                    if (key != null && item.imdbId.startsWith("tt")) {
                        val t = tmdbRo(key, item.imdbId, item.kind)
                        if (t != null) {
                            ro = t.overview
                            // titlul romanesc, unde difera de cel original; logo-ul (in engleza) cedeaza locul textului
                            if (!t.title.isNullOrBlank() && !t.title.equals(item.title, ignoreCase = true)) {
                                item.title = t.title
                                item.logo = null
                            }
                            if (t.backdrop != null) {
                                item.image = "https://image.tmdb.org/t/p/w1280" + t.backdrop
                                item.hero = "https://image.tmdb.org/t/p/original" + t.backdrop
                            }
                        }
                    }
                    if (ro.isNullOrBlank() && item.description.isNotBlank()) ro = translateRo(item.description)
                    if (!ro.isNullOrBlank()) item.description = ro
                }
            }
            for (j in jobs) {
                try {
                    j.get(12, java.util.concurrent.TimeUnit.SECONDS)
                } catch (e: Exception) {
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private class TmdbRo(val title: String?, val overview: String?, val backdrop: String?)

    /** Titlu, descriere (ro-RO) si imaginea de fundal de pe TMDB, dupa codul IMDb. */
    private fun tmdbRo(key: String, imdb: String, kind: String): TmdbRo? = try {
        val j = JSONObject(get("https://api.themoviedb.org/3/find/$imdb?api_key=$key&external_source=imdb_id&language=ro-RO"))
        val order = if (kind == "series") listOf("tv_results", "movie_results") else listOf("movie_results", "tv_results")
        var out: TmdbRo? = null
        for (k in order) {
            val arr = j.optJSONArray(k) ?: continue
            if (arr.length() > 0) {
                val o = arr.getJSONObject(0)
                val title = o.optString("title").ifEmpty { o.optString("name") }.trim().ifEmpty { null }
                val overview = o.optString("overview").trim().ifEmpty { null }
                val backdrop = o.optString("backdrop_path").trim().takeIf { it.startsWith("/") }
                out = TmdbRo(title, overview, backdrop)
                break
            }
        }
        out
    } catch (e: Exception) {
        null
    }

    private fun launchIntent(ctx: Context, pkg: String): Intent? =
        (ctx.packageManager.getLeanbackLaunchIntentForPackage(pkg) ?: ctx.packageManager.getLaunchIntentForPackage(pkg))
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    // ---------- TMDB: titluri populare (pe o platforma, in Romania) ----------

    private var tmdbGenres: Map<Int, String>? = null

    private fun tmdbGenreNames(key: String): Map<Int, String> {
        tmdbGenres?.let { return it }
        val m = HashMap<Int, String>()
        for (t in listOf("movie", "tv")) {
            try {
                val arr = JSONObject(get("https://api.themoviedb.org/3/genre/$t/list?api_key=$key&language=ro-RO")).optJSONArray("genres")
                if (arr != null) for (i in 0 until arr.length()) {
                    val g = arr.getJSONObject(i)
                    m[g.optInt("id")] = g.optString("name").replaceFirstChar { it.uppercase() }
                }
            } catch (e: Exception) {
            }
        }
        if (m.isNotEmpty()) tmdbGenres = m
        return m
    }

    private fun tmdbItems(key: String, url: String, open: Intent, forceType: String?): List<ShelfItem> {
        val res = JSONObject(get(url)).optJSONArray("results") ?: return emptyList()
        val gn = tmdbGenreNames(key)
        val out = ArrayList<ShelfItem>()
        for (i in 0 until minOf(res.length(), 12)) {
            val o = res.optJSONObject(i) ?: continue
            val type = forceType ?: o.optString("media_type")
            if (type != "movie" && type != "tv") continue
            val title = o.optString("title").ifEmpty { o.optString("name") }
            val bd = o.optString("backdrop_path").takeIf { it.startsWith("/") } ?: continue
            if (title.isEmpty()) continue
            val bits = ArrayList<String>()
            o.optString("release_date").ifEmpty { o.optString("first_air_date") }.take(4).takeIf { it.isNotEmpty() }?.let { bits.add(it) }
            o.optDouble("vote_average", 0.0).takeIf { it > 0 }?.let { bits.add("★ " + String.format("%.1f", it)) }
            o.optJSONArray("genre_ids")?.let { g ->
                val names = (0 until minOf(g.length(), 3)).mapNotNull { gn[g.optInt(it)] }
                if (names.isNotEmpty()) bits.add(names.joinToString(", "))
            }
            bits.add(if (type == "movie") "Film" else "Serial")
            val it = ShelfItem(
                title, "https://image.tmdb.org/t/p/w1280$bd", null, open,
                bits.joinToString("  ·  "), o.optString("overview").trim()
            )
            it.hero = "https://image.tmdb.org/t/p/original$bd"
            out.add(it)
        }
        return out
    }

    private fun interleave(a: List<ShelfItem>, b: List<ShelfItem>): List<ShelfItem> {
        val out = ArrayList<ShelfItem>()
        for (i in 0 until maxOf(a.size, b.size)) {
            if (i < a.size) out.add(a[i])
            if (i < b.size) out.add(b[i])
        }
        return out
    }

    private fun tmdbProvider(ctx: Context, pkg: String, provider: String): List<ShelfItem> {
        val key = tmdbKey(ctx) ?: return emptyList()
        val open = launchIntent(ctx, pkg) ?: return emptyList()
        val base = "https://api.themoviedb.org/3/discover/%s?api_key=$key&language=ro-RO&watch_region=RO" +
            "&with_watch_providers=$provider&sort_by=popularity.desc"
        val movies = try { tmdbItems(key, String.format(base, "movie"), open, "movie") } catch (e: Exception) { emptyList() }
        val tv = try { tmdbItems(key, String.format(base, "tv"), open, "tv") } catch (e: Exception) { emptyList() }
        val list = interleave(movies, tv)
        return list
    }

    /** Plex: titlurile gratuite pe Plex in Romania; daca nu sunt destule, tendintele saptamanii. */
    private fun plex(ctx: Context, pkg: String): List<ShelfItem> {
        val free = tmdbProvider(ctx, pkg, "538")
        if (free.size >= 6) {
            labels[pkg] = "GRATUIT PE PLEX"
            return free
        }
        val key = tmdbKey(ctx) ?: return emptyList()
        val open = launchIntent(ctx, pkg) ?: return emptyList()
        labels[pkg] = "ÎN TENDINȚE SĂPTĂMÂNA ACEASTA"
        val list = try {
            tmdbItems(key, "https://api.themoviedb.org/3/trending/all/week?api_key=$key&language=ro-RO", open, null)
        } catch (e: Exception) {
            emptyList()
        }
        return list
    }

    // ---------- YouTube (SmartTube): tendinte in Romania, prin instante publice Invidious ----------

    private val invidious = listOf("https://inv.nadeko.net", "https://invidious.nerdvpn.de", "https://yewtu.be")

    private val piped = listOf("https://api.piped.private.coffee", "https://pipedapi.kavin.rocks")

    private fun youtube(ctx: Context, pkg: String): List<ShelfItem> {
        val fallback = launchIntent(ctx, pkg) ?: return emptyList()
        for (host in piped) {
            try {
                val arr = org.json.JSONArray(get("$host/trending?region=RO"))
                val out = ArrayList<ShelfItem>()
                for (i in 0 until minOf(arr.length(), 24)) {
                    val v = arr.optJSONObject(i) ?: continue
                    val id = v.optString("url").substringAfter("v=", "").substringBefore('&')
                    val title = v.optString("title")
                    if (id.isEmpty() || title.isEmpty()) continue
                    val watch = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$id"))
                        .setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val open = if (watch.resolveActivity(ctx.packageManager) != null) watch else fallback
                    val bits = ArrayList<String>()
                    v.optString("uploaderName").takeIf { it.isNotEmpty() }?.let { bits.add(it) }
                    v.optLong("views", 0).takeIf { it > 0 }?.let { bits.add(views(it)) }
                    v.optString("uploadedDate").takeIf { it.isNotEmpty() && it != "null" }?.let { bits.add(it) }
                    val item = ShelfItem(title, "https://i.ytimg.com/vi/$id/hqdefault.jpg", null, open, bits.joinToString("  ·  "), "")
                    item.hero = "https://i.ytimg.com/vi/$id/maxresdefault.jpg"
                    out.add(item)
                }
                if (out.isNotEmpty()) return out
            } catch (e: Exception) {
                android.util.Log.w("AuraShelf", "piped $host failed: $e")
            }
        }
        for (host in invidious) {
            try {
                val arr = org.json.JSONArray(get("$host/api/v1/trending?region=RO"))
                val out = ArrayList<ShelfItem>()
                for (i in 0 until minOf(arr.length(), 24)) {
                    val v = arr.optJSONObject(i) ?: continue
                    val id = v.optString("videoId")
                    val title = v.optString("title")
                    if (id.isEmpty() || title.isEmpty()) continue
                    val watch = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$id"))
                        .setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    val open = if (watch.resolveActivity(ctx.packageManager) != null) watch else fallback
                    val bits = ArrayList<String>()
                    v.optString("author").takeIf { it.isNotEmpty() }?.let { bits.add(it) }
                    v.optLong("viewCount", 0).takeIf { it > 0 }?.let { bits.add(views(it)) }
                    v.optString("publishedText").takeIf { it.isNotEmpty() }?.let { bits.add(it) }
                    val item = ShelfItem(
                        title, "https://i.ytimg.com/vi/$id/hqdefault.jpg", null, open,
                        bits.joinToString("  ·  "), ""
                    )
                    item.hero = "https://i.ytimg.com/vi/$id/maxresdefault.jpg"
                    out.add(item)
                }
                if (out.isNotEmpty()) return out
            } catch (e: Exception) {
            }
        }
        return emptyList()
    }

    private fun views(n: Long): String = when {
        n >= 1_000_000 -> String.format("%.1f mil. vizionări", n / 1_000_000.0)
        n >= 1_000 -> "${n / 1_000} mii vizionări"
        else -> "$n vizionări"
    }

    // ---------- MX Player: videoclipurile tale recente de pe Shield ----------

    private fun localVideos(ctx: Context, pkg: String): List<ShelfItem> {
        val out = ArrayList<ShelfItem>()
        val uri = android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val proj = arrayOf(
            android.provider.MediaStore.Video.Media._ID,
            android.provider.MediaStore.Video.Media.DISPLAY_NAME,
            android.provider.MediaStore.Video.Media.DURATION,
            android.provider.MediaStore.Video.Media.DATE_ADDED
        )
        try {
            ctx.contentResolver.query(uri, proj, null, null, android.provider.MediaStore.Video.Media.DATE_ADDED + " DESC")?.use { c ->
                while (c.moveToNext() && out.size < 20) {
                    val id = c.getLong(0)
                    val name = (c.getString(1) ?: continue).substringBeforeLast('.')
                    val dur = c.getLong(2)
                    val item = android.content.ContentUris.withAppendedId(uri, id)
                    val open = Intent(Intent.ACTION_VIEW).setDataAndType(item, "video/*").setPackage(pkg)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    val min = dur / 60_000
                    val meta = if (min > 0) "$min min" else ""
                    out.add(ShelfItem(name.replace('_', ' ').replace('.', ' '), item.toString(), null, open, meta, ""))
                }
            }
        } catch (e: Exception) {
        }
        return out
    }

    private val genres = mapOf(
        "action" to "Acțiune", "adventure" to "Aventură", "animation" to "Animație", "comedy" to "Comedie",
        "crime" to "Crimă", "documentary" to "Documentar", "drama" to "Dramă", "family" to "Familie",
        "fantasy" to "Fantezie", "history" to "Istoric", "horror" to "Horror", "music" to "Muzică",
        "musical" to "Musical", "mystery" to "Mister", "romance" to "Romantic", "science fiction" to "SF",
        "sci-fi" to "SF", "thriller" to "Thriller", "war" to "Război", "western" to "Western",
        "biography" to "Biografic", "sport" to "Sport", "reality-tv" to "Reality", "talk-show" to "Talk-show",
        "game-show" to "Concurs", "news" to "Știri", "short" to "Scurtmetraj", "film-noir" to "Film noir"
    )

    private fun genreRo(g: String): String = genres[g.trim().lowercase()] ?: g

    private val translated = HashMap<String, String>()

    private fun translateRo(text: String): String? {
        synchronized(translated) { translated[text]?.let { return it } }
        return try {
            val q = java.net.URLEncoder.encode(text, "UTF-8")
            val body = get("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=ro&dt=t&q=$q")
            // raspuns: [[["fragment tradus","original",...],["...","..."]], ...]
            val parts = org.json.JSONArray(body).getJSONArray(0)
            val sb = StringBuilder()
            for (i in 0 until parts.length()) sb.append(parts.getJSONArray(i).optString(0))
            val out = sb.toString().trim()
            if (out.isNotEmpty()) synchronized(translated) { translated[text] = out }
            out
        } catch (e: Exception) {
            null
        }
    }
}

/** Incarcator de imagini simplu, cu cache in memorie si micsorare la marimea cardului. */
object ShelfImages {
    var appContext: Context? = null

    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())
    // destul de mare cat imaginile mari (fundalurile titlurilor) sa nu le scoata pe ale cardurilor:
    // un card scos din cache se descarca din nou si sta gol (negru) pana soseste
    private val cache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 4).coerceIn(48L * 1024 * 1024, 160L * 1024 * 1024).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /**
     * onReady: daca e dat, imaginea veche ramane pe loc pana soseste cea noua, iar
     * apelantul face singur tranzitia (fara resetarea transparentei -> fara clipire).
     */
    fun load(url: String, maxW: Int, target: ImageView, onReady: ((Boolean) -> Unit)? = null) {
        val key = "$url@$maxW"
        // aceeasi imagine e deja afisata (ex. la reafisarea listei): nu o stergem si nu o reincarcam
        if (target.tag == key && target.drawable != null) {
            onReady?.invoke(true)
            return
        }
        target.tag = key
        cache.get(key)?.let {
            target.setImageBitmap(it)
            onReady?.invoke(true)
            return
        }
        if (onReady == null) target.setImageDrawable(null)
        pool.execute {
            val bmp = if (url.startsWith("content://")) {
                try {
                    appContext?.contentResolver?.loadThumbnail(Uri.parse(url), android.util.Size(maxW, maxW * 9 / 16), null)
                } catch (t: Throwable) {
                    null
                }
            } else try {
                val bytes = try {
                    URL(url).openStream().use { it.readBytes() }
                } catch (e: Exception) {
                    // nu toate videoclipurile au miniatura maxres: incercam varianta mai mica
                    if (url.contains("maxresdefault")) URL(url.replace("maxresdefault", "hqdefault")).openStream().use { it.readBytes() }
                    else throw e
                }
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
            if (bmp != null) cache.put(key, bmp)
            main.post {
                if (target.tag == key) {
                    if (onReady != null) {
                        if (bmp != null) target.setImageBitmap(bmp)
                        onReady(bmp != null)
                    } else if (bmp != null) {
                        target.alpha = 0f
                        target.setImageBitmap(bmp)
                        target.animate().alpha(1f).setDuration(260).start()
                    }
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
    val list = RecyclerView(ctx)
    private val topRow = LinearLayout(ctx)

    /** Titlul selectat in rand, pozitia lui si cate sunt (null = focusul a iesit din rand). */
    var onItemFocus: ((ShelfItem?, Int, Int) -> Unit)? = null

    /** Ceasul si eticheta se ascund in modul imersiv. */
    fun setChromeVisible(v: Boolean) {
        val a = if (v) 1f else 0f
        topRow.animate().alpha(a).setDuration(240).start()
        title.animate().alpha(a).setDuration(240).start()
    }
    private val hero = FrameLayout(ctx)
    private val heroGlyph = ImageView(ctx)
    private val heroName = TextView(ctx)
    private val adapter = ShelfAdapter()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newCachedThreadPool()
    private var currentPkg: String? = null
    private var items: List<ShelfItem> = emptyList()
    private val shelfH: Int

    init {
        ShelfImages.appContext = ctx.applicationContext
        orientation = VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(dp(9), dp(22), 0, dp(14))

        val top = topRow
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

    /** Incarca dinainte randurile aplicatiilor din dock, ca sa apara imediat la selectie. */
    fun prefetch(pkgs: List<String>) {
        for (p in pkgs) if (ShelfProviders.supports(p)) worker.execute {
            try {
                val n = ShelfProviders.load(context, p).size
                android.util.Log.i("AuraShelf", "prefetch $p -> $n items")
            } catch (t: Throwable) {
                android.util.Log.w("AuraShelf", "prefetch $p failed", t)
            }
        }
    }

    /** Apelat cand se selecteaza o aplicatie din dock. */
    fun show(app: AppEntry) {
        if (app.pkg == currentPkg) return
        currentPkg = app.pkg
        title.text = app.label.uppercase()
        showHero(app)
        if (!ShelfProviders.supports(app.pkg)) return
        title.text = app.label.uppercase() + "  ·  se încarcă…"
        val pkg = app.pkg
        worker.execute {
            val loaded = try {
                ShelfProviders.load(context, pkg)
            } catch (t: Throwable) {
                android.util.Log.w("AuraShelf", "load $pkg failed", t)
                emptyList()
            }
            android.util.Log.i("AuraShelf", "load $pkg -> ${loaded.size} items")
            main.post {
                if (currentPkg != pkg) return@post
                if (loaded.isEmpty()) {
                    title.text = app.label.uppercase() + "  ·  nimic de afișat acum"
                    return@post
                }
                items = loaded
                adapter.notifyDataSetChanged()
                list.scrollToPosition(0)
                title.text = app.label.uppercase() + "  ·  " + ShelfProviders.label(pkg)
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
                if (has) {
                    val p = vh.bindingAdapterPosition
                    if (p in items.indices) onItemFocus?.invoke(items[p], p, items.size)
                } else {
                    // intre doua carduri focusul trece scurt prin nimic: verificam dupa un cadru
                    main.post { if (!list.hasFocus()) onItemFocus?.invoke(null, -1, 0) }
                }
                // cardul marit trebuie sa fie desenat peste vecini (altfel vecinul din dreapta
                // il acopera pe margini in timpul animatiei: palpaie la fiecare mutare)
                box.translationZ = if (has) 1f else 0f
                card.foreground = if (has) ring else null
                card.animate().scaleX(if (has) 1.14f else 1f).scaleY(if (has) 1.14f else 1f)
                    .translationZ(if (has) dp(26).toFloat() else 0f)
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
            val img = it.image
            val lg = it.logo
            if (img != null) ShelfImages.load(img, w, holder.img) else holder.img.setImageDrawable(null)
            if (lg != null) {
                holder.name.visibility = View.INVISIBLE
                holder.logo.visibility = View.VISIBLE
                ShelfImages.load(lg, w / 2, holder.logo)
            } else {
                holder.logo.visibility = View.GONE
                holder.name.visibility = View.VISIBLE
            }
        }
    }
}


/**
 * Modul imersiv: imaginea titlului selectat pe tot ecranul (cu zoom lent), plus logo/titlu,
 * an, nota, genuri si descriere, ca pe Apple TV. Doua imagini pentru trecere lina intre titluri.
 */
class ImmersiveView(ctx: Context, private val dp: (Int) -> Int) : FrameLayout(ctx) {
    private val artA = ImageView(ctx)
    private val artB = ImageView(ctx)
    private var front = artA
    private val logo = ImageView(ctx)
    private val name = TextView(ctx)
    private val meta = TextView(ctx)
    private val desc = TextView(ctx)
    private val info = LinearLayout(ctx)
    private var current: ShelfItem? = null
    private val screenW = ctx.resources.displayMetrics.widthPixels
    private val dots = LinearLayout(ctx)
    private val hint = TextView(ctx)

    init {
        alpha = 0f
        visibility = GONE
        setBackgroundColor(Color.BLACK)
        for (v in listOf(artA, artB)) {
            v.scaleType = ImageView.ScaleType.CENTER_CROP
            v.alpha = 0f
            addView(v, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }
        // umbre pentru lizibilitate: stanga (text) si jos (randul de titluri)
        val left = View(ctx)
        left.background = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.argb(200, 0, 0, 0), Color.argb(90, 0, 0, 0), Color.TRANSPARENT)
        )
        addView(left, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        val bottom = View(ctx)
        bottom.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, Color.argb(130, 0, 0, 0), Color.argb(235, 0, 0, 0))
        )
        addView(bottom, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        info.orientation = LinearLayout.VERTICAL
        logo.scaleType = ImageView.ScaleType.FIT_START
        logo.adjustViewBounds = true
        info.addView(logo, LinearLayout.LayoutParams(dp(360), dp(110)))
        name.textSize = 40f
        name.setTextColor(Color.WHITE)
        name.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        name.maxLines = 2
        info.addView(name)
        meta.textSize = 14f
        meta.setTextColor(Color.argb(210, 255, 255, 255))
        meta.setPadding(0, dp(12), 0, dp(8))
        info.addView(meta)
        desc.textSize = 15f
        desc.setTextColor(Color.argb(225, 255, 255, 255))
        desc.maxLines = 3
        desc.ellipsize = TextUtils.TruncateAt.END
        desc.setLineSpacing(0f, 1.15f)
        info.addView(desc, LinearLayout.LayoutParams(dp(440), LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(info, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            leftMargin = dp(53); topMargin = dp(56)
        })

        // puncte de pagina + indiciu, deasupra barei cu aplicatii
        dots.orientation = LinearLayout.HORIZONTAL
        dots.gravity = Gravity.CENTER
        addView(dots, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        hint.text = "OK deschide  ·  ◀ ▶ alte titluri  ·  ▼ aplicații"
        hint.textSize = 12f
        hint.setTextColor(Color.argb(150, 255, 255, 255))
        info.addView(hint, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(16)
        })
    }

    /** Cat de sus stau punctele (deasupra barei cu aplicatii). */
    fun setDotsBottom(px: Int) {
        (dots.layoutParams as LayoutParams).bottomMargin = px
        dots.requestLayout()
    }

    fun setPage(index: Int, count: Int) {
        if (dots.childCount != count) {
            dots.removeAllViews()
            for (i in 0 until count) {
                val d = View(context)
                d.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
                dots.addView(d, LinearLayout.LayoutParams(dp(6), dp(6)).apply { leftMargin = dp(4); rightMargin = dp(4) })
            }
        }
        for (i in 0 until dots.childCount) {
            val d = dots.getChildAt(i)
            val on = i == index
            d.animate().alpha(if (on) 1f else 0.35f).scaleX(if (on) 1.35f else 1f).scaleY(if (on) 1.35f else 1f)
                .setDuration(200).start()
        }
    }

    fun open() {
        visibility = VISIBLE
        animate().alpha(1f).setDuration(380).setInterpolator(PathInterpolator(0.23f, 1f, 0.32f, 1f)).start()
    }

    fun close() {
        current = null
        animate().alpha(0f).setDuration(300).withEndAction { visibility = GONE }.start()
    }

    fun show(item: ShelfItem) {
        if (item === current) return
        current = item
        // imaginea noua intra peste cea veche, cu un zoom lent ca la Apple TV
        val next = if (front === artA) artB else artA
        next.animate().cancel()
        next.alpha = 0f
        next.scaleX = 1.06f
        next.scaleY = 1.06f
        val big = item.hero ?: item.image
        // Imaginea veche ramane pe ecran pana cand cea noua e gata (altfel, cat se descarca,
        // se vedea fundalul negru: clipire la fiecare stanga/dreapta). Abia apoi se face tranzitia.
        val reveal = { ok: Boolean ->
            if (current === item && ok) {
                next.animate().cancel()
                // ordinea prin adancime (Z), nu prin bringToFront(): acela cere rearanjarea
                // intregului ecran, inclusiv a randului de carduri, chiar in timpul animatiei
                for (i in 0 until childCount) {
                    val c = getChildAt(i)
                    if (c !== artA && c !== artB && c.translationZ != 2f) {
                        c.outlineProvider = null // fara umbre
                        c.translationZ = 2f // umbrele si textul raman deasupra imaginilor
                    }
                }
                artA.outlineProvider = null
                artB.outlineProvider = null
                next.translationZ = 1f
                val old = front
                if (old !== next) old.translationZ = 0f
                if (old !== next) {
                    old.animate().cancel()
                    old.animate().alpha(0f).setStartDelay(300).setDuration(400).start()
                }
                next.animate().alpha(1f).setStartDelay(0).setDuration(520).start()
                next.animate().scaleX(1f).scaleY(1f).setStartDelay(0).setDuration(9000).start()
                front = next
            }
        }
        if (big != null) ShelfImages.load(big, screenW, next) { ok -> reveal(ok) }

        val lg = item.logo
        if (lg != null) {
            logo.visibility = VISIBLE
            name.visibility = GONE
            ShelfImages.load(lg, dp(360), logo)
        } else {
            logo.visibility = GONE
            name.visibility = VISIBLE
            name.text = item.title
        }
        meta.text = item.meta
        desc.text = item.description
        desc.visibility = if (item.description.isEmpty()) GONE else VISIBLE
        info.alpha = 0f
        info.translationY = dp(8).toFloat()
        info.animate().alpha(1f).translationY(0f).setStartDelay(120).setDuration(360)
            .setInterpolator(PathInterpolator(0.23f, 1f, 0.32f, 1f)).start()
    }
}
