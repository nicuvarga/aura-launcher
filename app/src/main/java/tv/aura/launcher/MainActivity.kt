package tv.aura.launcher

import android.app.Activity
import android.app.ActivityOptions
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.concurrent.thread

class AppEntry(
    val pkg: String,
    val label: String,
    val intent: Intent,
    val art: Drawable?,
    val isBanner: Boolean,
    val synthetic: Boolean = false,
    var glyph: android.graphics.Bitmap? = null
)

sealed class Item
object HeaderItem : Item()
class TitleItem(val text: String) : Item()
class AppItem(val app: AppEntry, val fav: Boolean) : Item()

class MainActivity : Activity() {

    companion object {
        const val COLS = 5
        const val T_HEADER = 0
        const val T_TITLE = 1
        const val T_FAV = 2
        const val T_APP = 3
        const val SETTINGS_ID = "aura.settings"
        const val WALLPAPER_ID = "aura.wallpaper"
        const val ALARM_ID = "aura.alarm"
        const val UPDATE_ID = "aura.update"
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        val DEFAULT_FAVS = listOf(
            "com.netflix.ninja",
            "com.google.android.youtube.tv",
            "com.plexapp.android",
            "org.xbmc.kodi",
            "com.disney.disneyplus",
            "com.amazon.amazonvideo.livingroom",
            "com.amazon.amazonvideo.livingroom.nvidia",
            "com.spotify.tv.android"
        )
    }

    private lateinit var rv: RecyclerView
    private lateinit var bg: BackgroundView
    private lateinit var backdrop: GlassBackdrop
    private lateinit var shelf: TopShelfView
    private lateinit var immersive: ImmersiveView
    private lateinit var glassMenu: GlassMenuView
    private var immersiveOn = false
    private val autoHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val autoAdvance = Runnable { advanceShelf() }
    private val adapter = AppsAdapter()
    private var apps: List<AppEntry> = emptyList()
    private var items: List<Item> = emptyList()
    private var lastPkg: String? = null
    private var cardW = 0
    private var cardH = 0
    private val prefs by lazy { getSharedPreferences("aura", Context.MODE_PRIVATE) }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            loadApps()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val side = dp(44)
        val gap = dp(9)
        cardW = (resources.displayMetrics.widthPixels - 2 * side) / COLS - 2 * gap
        cardH = cardW * 9 / 16

        val root = FrameLayout(this)
        bg = BackgroundView(this)
        root.addView(bg, FrameLayout.LayoutParams(MATCH, MATCH))
        backdrop = GlassBackdrop(bg)
        shelf = TopShelfView(this, { dp(it) }, cardW)
        immersive = ImmersiveView(this) { dp(it) }
        root.addView(immersive, FrameLayout.LayoutParams(MATCH, MATCH))
        backdrop.extraLayers = listOf(immersive)
        shelf.onItemFocus = { item, index, count ->
            if (item != null) {
                enterImmersive(item)
                immersive.setPage(index, count)
                scheduleAdvance()
            } else {
                exitImmersive()
            }
        }

        rv = RecyclerView(this)
        rv.clipChildren = false
        rv.clipToPadding = false
        rv.setPadding(side, 0, side, dp(40))
        rv.overScrollMode = View.OVER_SCROLL_NEVER
        rv.itemAnimator = null
        val glm = GridLayoutManager(this, COLS)
        glm.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                val t = adapter.getItemViewType(position)
                return if (t == T_HEADER || t == T_TITLE) COLS else 1
            }
        }
        rv.layoutManager = glm
        rv.addItemDecoration(GlassDockDecoration())
        rv.adapter = adapter
        root.addView(rv, FrameLayout.LayoutParams(MATCH, MATCH))
        glassMenu = GlassMenuView(this, { dp(it) }, backdrop)
        glassMenu.onClosed = { rv.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS }
        root.addView(glassMenu, FrameLayout.LayoutParams(MATCH, MATCH))
        // sticla trebuie redesenata cand se schimba fundalul din spate sau cand se misca lista
        backdrop.onUpdated = { refreshGlass() }
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                refreshGlass()
            }
        })

        setContentView(root)

        val filter = IntentFilter()
        filter.addAction(Intent.ACTION_PACKAGE_ADDED)
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED)
        filter.addAction(Intent.ACTION_PACKAGE_CHANGED)
        filter.addDataScheme("package")
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        AlarmScheduler.schedule(this)
        loadApps()
    }

    override fun onDestroy() {
        unregisterReceiver(receiver)
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()
        bg.reload(wallpaperDir(), prefs.getString("bg", "auto") ?: "auto")
        bg.start()
        backdrop.start()
        Updater.checkQuietly(this) { r ->
            Toast.makeText(
                this, "Actualizare disponibilă: build ${r.build}. Deschide „Actualizare” din aplicații.", Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onStop() {
        backdrop.stop()
        bg.stop()
        super.onStop()
    }

    /**
     * Titlul selectat in randul de sus umple ecranul; jos ramane doar bara cu aplicatii (dock),
     * restul (ceasul, randul de carduri, lista de aplicatii) dispare. Stanga/dreapta schimba titlul.
     */
    private fun enterImmersive(item: ShelfItem) {
        immersive.show(item)
        if (immersiveOn) return
        // unde sunt acum marginile dock-ului
        var dockTop = Float.MAX_VALUE
        var dockBottom = -1f
        for (i in 0 until rv.childCount) {
            val c = rv.getChildAt(i)
            if (rv.getChildViewHolder(c).itemViewType == T_FAV) {
                dockTop = minOf(dockTop, c.top.toFloat())
                dockBottom = maxOf(dockBottom, c.bottom.toFloat())
            }
        }
        if (dockBottom < 0f) return
        immersiveOn = true
        immersive.open()
        val target = rv.height - dp(30) - dockBottom
        // punctele stau chiar deasupra barei mutate, cu loc pentru panoul de sticla si placa marita
        val dockTopOnScreen = dockTop + target - dp(8)
        immersive.setDotsBottom((rv.height - dockTopOnScreen).toInt() + dp(22))
        val ease = PathInterpolator(0.23f, 1f, 0.32f, 1f)
        rv.animate().translationY(target).setDuration(480).setInterpolator(ease)
            .setUpdateListener { refreshGlass() } // sticla se muta: refractia o urmeaza
            .start()
        for (i in 0 until rv.childCount) {
            val c = rv.getChildAt(i)
            if (rv.getChildViewHolder(c).itemViewType != T_FAV) c.animate().alpha(0f).setDuration(220).start()
        }
        rv.invalidate()
    }

    /** In modul imersiv, daca nu apesi nimic, titlurile trec singure la 8 secunde. */
    private fun scheduleAdvance() {
        autoHandler.removeCallbacks(autoAdvance)
        if (immersiveOn) autoHandler.postDelayed(autoAdvance, 8_000L)
    }

    private fun advanceShelf() {
        if (!immersiveOn) return
        val list = shelf.list
        val focused = list.focusedChild ?: return
        val pos = list.getChildAdapterPosition(focused)
        val count = list.adapter?.itemCount ?: 0
        if (pos < 0 || count < 2) return
        val next = (pos + 1) % count
        list.scrollToPosition(next)
        list.post { list.findViewHolderForAdapterPosition(next)?.itemView?.requestFocus() }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // orice apasare reporneste numaratoarea, ca sa nu sara titlul cand te uiti la el
        if (immersiveOn && event.action == KeyEvent.ACTION_DOWN) scheduleAdvance()
        return super.dispatchKeyEvent(event)
    }

    override fun onPause() {
        autoHandler.removeCallbacks(autoAdvance)
        super.onPause()
    }

    private fun exitImmersive() {
        autoHandler.removeCallbacks(autoAdvance)
        if (!immersiveOn) return
        immersiveOn = false
        immersive.close()
        shelf.setChromeVisible(true)
        rv.animate().translationY(0f).setDuration(420).setInterpolator(PathInterpolator(0.23f, 1f, 0.32f, 1f))
            .setUpdateListener { refreshGlass() } // sticla se muta: refractia o urmeaza
            .start()
        for (i in 0 until rv.childCount) rv.getChildAt(i).animate().alpha(1f).setDuration(300).start()
        rv.invalidate()
    }

    /** Meniu din sticla; cat e deschis, focusul nu poate scapa pe placile din spate. */
    private fun openMenu(heading: String, items: List<String>, onPick: (Int) -> Unit) {
        glassMenu.show(heading, items, onPick)
        rv.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
    }

    private fun refreshGlass() {
        glassMenu.refresh()
        rv.invalidate()
        for (i in 0 until rv.childCount) {
            val vh = rv.getChildViewHolder(rv.getChildAt(i))
            if (vh is AppVH) vh.art.invalidate()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        goHome()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        goHome()
    }

    private fun goHome() {
        if (glassMenu.isOpen) {
            glassMenu.close()
            return
        }
        exitImmersive()
        if (items.size < 2) return
        rv.scrollToPosition(0)
        focusPosition(1)
    }

    private fun focusPosition(pos: Int) {
        rv.post {
            val v = rv.layoutManager?.findViewByPosition(pos)
            v?.requestFocus()
        }
    }

    // ---------- data ----------

    private fun loadApps() {
        thread {
            val list = queryApps()
            runOnUiThread {
                apps = list
                rebuild()
            }
        }
    }

    private fun queryApps(): List<AppEntry> {
        val pm = packageManager
        val map = LinkedHashMap<String, AppEntry>()
        val cats = listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)
        for (cat in cats) {
            val q = Intent(Intent.ACTION_MAIN).addCategory(cat)
            for (ri in pm.queryIntentActivities(q, 0)) {
                val ai = ri.activityInfo ?: continue
                if (ai.packageName == packageName || map.containsKey(ai.packageName)) continue
                val banner: Drawable? = try {
                    ai.loadBanner(pm) ?: ai.applicationInfo.loadBanner(pm)
                } catch (e: Exception) {
                    null
                }
                val art: Drawable? = banner ?: try {
                    ri.loadIcon(pm)
                } catch (e: Exception) {
                    null
                }
                val launch = Intent(Intent.ACTION_MAIN)
                    .addCategory(cat)
                    .setClassName(ai.packageName, ai.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                map[ai.packageName] = AppEntry(
                    ai.packageName,
                    ri.loadLabel(pm).toString(),
                    launch,
                    art,
                    banner != null
                )
            }
        }
        val settingsIntent = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val settingsIcon: Drawable? = try {
            val ri = pm.resolveActivity(settingsIntent, 0)
            ri?.loadIcon(pm)
        } catch (e: Exception) {
            null
        }
        map[SETTINGS_ID] = AppEntry(SETTINGS_ID, "Setări", settingsIntent, settingsIcon, false, true)
        map[WALLPAPER_ID] = AppEntry(
            WALLPAPER_ID, "Fundal", Intent(), getDrawable(android.R.drawable.ic_menu_gallery), false, true
        )
        map[ALARM_ID] = AppEntry(
            ALARM_ID, "Alarmă", Intent(), getDrawable(android.R.drawable.ic_lock_idle_alarm), false, true
        )
        map[UPDATE_ID] = AppEntry(
            UPDATE_ID, "Actualizare", Intent(), getDrawable(android.R.drawable.stat_sys_download), false, true
        )
        for (e in map.values) {
            val icon: Drawable? = if (e.synthetic) e.art else try {
                pm.getApplicationIcon(e.pkg)
            } catch (ex: Exception) {
                null
            }
            val banner = if (e.isBanner) e.art else null
            e.glyph = try {
                GlassIcons.glyph(banner, icon)
            } catch (t: Throwable) {
                null
            } ?: GlassIcons.textGlyph(e.label)
        }
        return map.values.toList()
    }

    private fun favorites(): MutableList<String> {
        val saved = prefs.getString("favs", null)
        if (saved != null) {
            val favs = saved.split("|").filter { it.isNotEmpty() }.toMutableList()
            // o singura data: aplicatiile care au rand de continut intra in dock (randul apare doar pentru dock)
            if (!prefs.getBoolean("feeds_in_dock_v1", false) && apps.isNotEmpty()) {
                val at = favs.indexOf(SETTINGS_ID).let { if (it < 0) favs.size else it }
                var k = at
                for (a in apps.sortedBy { it.label.lowercase() }) {
                    if (!a.synthetic && a.pkg !in favs && ShelfProviders.supports(a.pkg)) favs.add(k++, a.pkg)
                }
                saveFavorites(favs)
                prefs.edit().putBoolean("feeds_in_dock_v1", true).apply()
            }
            return favs
        }
        val installed = apps.map { it.pkg }.toSet()
        val favs = DEFAULT_FAVS.filter { it in installed }.toMutableList()
        for (a in apps) if (!a.synthetic && a.pkg !in favs && ShelfProviders.supports(a.pkg)) favs.add(a.pkg)
        for (a in apps.sortedBy { it.label.lowercase() }) {
            if (favs.size >= COLS - 1) break
            if (a.pkg !in favs && !a.synthetic) favs.add(a.pkg)
        }
        favs.add(SETTINGS_ID)
        saveFavorites(favs)
        return favs
    }

    private fun saveFavorites(favs: List<String>) {
        prefs.edit().putString("favs", favs.joinToString("|")).apply()
    }

    private fun rebuild() {
        if (apps.isEmpty()) return
        val favIds = favorites()
        val byPkg = apps.associateBy { it.pkg }
        val favs = favIds.mapNotNull { byPkg[it] }
        val favSet = favIds.toSet()
        val rest = apps.filter { it.pkg !in favSet }.sortedBy { it.label.lowercase() }

        val list = ArrayList<Item>()
        list.add(HeaderItem)
        for (a in favs) list.add(AppItem(a, true))
        if (rest.isNotEmpty()) {
            list.add(TitleItem("Toate aplicațiile"))
            for (a in rest) list.add(AppItem(a, false))
        }
        items = list
        adapter.notifyDataSetChanged()
        shelf.prefetch(favs.map { it.pkg })

        var idx = items.indexOfFirst { it is AppItem && it.app.pkg == lastPkg }
        if (idx < 0) idx = 1
        if (idx <= COLS) rv.scrollToPosition(0) else rv.scrollToPosition(idx)
        focusPosition(idx)
    }

    // ---------- actions ----------

    private fun wallpaperDir(): java.io.File? = getExternalFilesDir("wallpapers")

    private fun showWallpaperDialog() {
        val names = arrayOf("Automat (pozele și video-urile mele)", "Aurora", "Apus", "Ocean", "Noapte")
        val modes = arrayOf("auto", "aurora", "apus", "ocean", "noapte")
        openMenu("Fundal", names.toList()) { which ->
                val mode = modes[which]
                prefs.edit().putString("bg", mode).apply()
                bg.reload(wallpaperDir(), mode)
                bg.start()
                if (mode == "auto" && !bg.hasMedia()) {
                    Toast.makeText(
                        this,
                        "Nu am găsit poze sau video. Pune-le în: " + wallpaperDir()?.absolutePath,
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
    }

    private fun showUpdateDialog() {
        val mine = Updater.installedBuild(this)
        Toast.makeText(this, "Caut actualizări…", Toast.LENGTH_SHORT).show()
        Updater.check { r ->
            if (isFinishing) return@check
            if (r == null) {
                openMenu("Build instalat: $mine · nu pot verifica (internet?)", listOf("Încearcă din nou", "Închide")) {
                    if (it == 0) showUpdateDialog()
                }
                return@check
            }
            if (r.build <= mine) {
                openMenu("Ai ultima versiune (build $mine)", listOf("Reinstalează build ${r.build}", "Închide")) {
                    if (it == 0) startUpdate(r)
                }
                return@check
            }
            openMenu("Build nou: ${r.build} (instalat: $mine)", listOf("Descarcă și instalează", "Mai târziu")) {
                if (it == 0) startUpdate(r)
            }
        }
    }

    private fun startUpdate(r: Updater.Release) {
        if (!Updater.canInstall(this)) {
            Toast.makeText(
                this, "Permite instalarea pentru Aura, apoi deschide din nou „Actualizare”.", Toast.LENGTH_LONG
            ).show()
            Updater.openInstallPermission(this)
            return
        }
        val toast = Toast.makeText(this, "Descarc build ${r.build}…", Toast.LENGTH_SHORT)
        toast.show()
        var shown = 0
        Updater.downloadAndInstall(this, r, { p ->
            if (p >= shown + 25 && p < 100) {
                shown = p - p % 25
                Toast.makeText(this, "Descarc build ${r.build}: $shown%", Toast.LENGTH_SHORT).show()
            }
        }) { err ->
            if (err != null) {
                Toast.makeText(this, "Actualizarea a eșuat: $err", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "Gata. Confirmă instalarea pe ecran.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showAlarmDialog() {
        val times = intArrayOf(360, 390, 420, 450, 480, 540)
        val names = ArrayList<String>()
        names.add("Oprită")
        for (t in times) names.add(String.format("Zilnic la %02d:%02d", t / 60, t % 60))
        names.add("Probă: sună peste 1 minut")
        val now = if (AlarmScheduler.isOn(this)) {
            val m = AlarmScheduler.minutes(this)
            String.format("Alarmă: zilnic la %02d:%02d", m / 60, m % 60)
        } else {
            "Alarmă: oprită"
        }
        openMenu(now, names) { which ->
            when {
                which == 0 -> {
                    AlarmScheduler.set(this, false, AlarmScheduler.minutes(this))
                    Toast.makeText(this, "Alarma este oprită", Toast.LENGTH_SHORT).show()
                }
                which <= times.size -> {
                    val t = times[which - 1]
                    AlarmScheduler.set(this, true, t)
                    Toast.makeText(
                        this, String.format("Alarma sună zilnic la %02d:%02d", t / 60, t % 60), Toast.LENGTH_SHORT
                    ).show()
                }
                else -> {
                    AlarmScheduler.scheduleTest(this, 60_000L)
                    Toast.makeText(this, "Proba sună peste 1 minut", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun launch(app: AppEntry, from: View) {
        if (app.pkg == WALLPAPER_ID) {
            showWallpaperDialog()
            return
        }
        if (app.pkg == ALARM_ID) {
            showAlarmDialog()
            return
        }
        if (app.pkg == UPDATE_ID) {
            showUpdateDialog()
            return
        }
        try {
            val opts = ActivityOptions.makeScaleUpAnimation(from, 0, 0, from.width, from.height)
            startActivity(app.intent, opts.toBundle())
        } catch (e: Exception) {
            Toast.makeText(this, "Nu pot porni ${app.label}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showMenu(app: AppEntry) {
        val favs = favorites()
        val isFav = app.pkg in favs
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()

        if (isFav) {
            val i = favs.indexOf(app.pkg)
            if (i > 0) {
                labels.add("Mută la stânga")
                actions.add {
                    favs.removeAt(i)
                    favs.add(i - 1, app.pkg)
                    saveFavorites(favs)
                    rebuild()
                }
            }
            if (i < favs.size - 1) {
                labels.add("Mută la dreapta")
                actions.add {
                    favs.removeAt(i)
                    favs.add(i + 1, app.pkg)
                    saveFavorites(favs)
                    rebuild()
                }
            }
            labels.add("Scoate din dock")
            actions.add {
                favs.remove(app.pkg)
                saveFavorites(favs)
                rebuild()
            }
        } else {
            labels.add("Adaugă în dock")
            actions.add {
                favs.add(app.pkg)
                saveFavorites(favs)
                rebuild()
            }
        }
        if (!app.synthetic) {
            labels.add("Informații aplicație")
            actions.add {
                startSafely(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + app.pkg))
                )
            }
            labels.add("Dezinstalează")
            actions.add {
                startSafely(Intent(Intent.ACTION_DELETE, Uri.parse("package:" + app.pkg)))
            }
        }

        openMenu(app.label, labels) { which -> actions[which].invoke() }
    }

    private fun startSafely(i: Intent) {
        try {
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            Toast.makeText(this, "Acțiune indisponibilă", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------- UI ----------

    private fun tileBackground(pkg: String): Drawable {
        val hue = ((pkg.hashCode() % 360) + 360) % 360
        val c1 = Color.HSVToColor(floatArrayOf(hue.toFloat(), 0.50f, 0.46f))
        val c2 = Color.HSVToColor(floatArrayOf(((hue + 40) % 360).toFloat(), 0.60f, 0.22f))
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(c1, c2))
    }

    inner class AppVH(val rootView: LinearLayout, val art: ImageView, val label: TextView) :
        RecyclerView.ViewHolder(rootView)

    inner class PlainVH(v: View) : RecyclerView.ViewHolder(v)

    inner class AppsAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemCount(): Int = items.size

        override fun getItemViewType(position: Int): Int {
            return when (val x = items[position]) {
                is HeaderItem -> T_HEADER
                is TitleItem -> T_TITLE
                is AppItem -> if (x.fav) T_FAV else T_APP
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val ctx = parent.context
            if (viewType == T_HEADER) {
                // randul de sus: ceasul + continutul aplicatiei selectate in dock
                (shelf.parent as? ViewGroup)?.removeView(shelf)
                shelf.layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
                return PlainVH(shelf).also { it.setIsRecyclable(false) }
            }
            if (viewType == T_TITLE) {
                val tv = TextView(ctx)
                tv.textSize = 13f
                tv.setTextColor(Color.argb(150, 255, 255, 255))
                tv.letterSpacing = 0.08f
                tv.setPadding(dp(9), dp(34), 0, dp(6))
                tv.layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
                return PlainVH(tv)
            }

            val radius = dp(14).toFloat()
            val art = ImageView(ctx)
            art.layoutParams = LinearLayout.LayoutParams(cardW, cardH)
            art.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radius)
                }
            }
            art.clipToOutline = true
            // sticla e transparenta: umbra de sub placa s-ar vedea prin ea si ar clipi la fiecare focus
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                art.outlineAmbientShadowColor = Color.TRANSPARENT
                art.outlineSpotShadowColor = Color.TRANSPARENT
            }
            val glass = GlassTileDrawable(radius, resources.displayMetrics.density, art, backdrop)
            art.background = glass
            art.scaleType = ImageView.ScaleType.FIT_CENTER
            art.setPadding((cardW * 0.17f).toInt(), (cardH * 0.24f).toInt(), (cardW * 0.17f).toInt(), (cardH * 0.24f).toInt())

            val label = TextView(ctx)
            label.textSize = 12f
            label.setTextColor(Color.WHITE)
            label.gravity = Gravity.CENTER
            label.maxLines = 1
            label.ellipsize = TextUtils.TruncateAt.END
            label.alpha = 0f
            label.setPadding(0, dp(12), 0, 0)
            label.layoutParams = LinearLayout.LayoutParams(cardW, WRAP)

            val box = LinearLayout(ctx)
            box.orientation = LinearLayout.VERTICAL
            box.gravity = Gravity.CENTER_HORIZONTAL
            box.isFocusable = true
            box.clipChildren = false
            box.clipToPadding = false
            box.setPadding(0, dp(9), 0, dp(4))
            box.layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
            box.addView(art)
            box.addView(label)

            val vh = AppVH(box, art, label)

            box.setOnFocusChangeListener { _, has ->
                val s = if (has) 1.22f else 1f
                box.translationZ = if (has) 1f else 0f
                (art.tag as? android.animation.Animator)?.cancel()
                val glassAnim = android.animation.ValueAnimator.ofFloat(glass.focus, if (has) 1f else 0f)
                glassAnim.duration = 220
                glassAnim.interpolator = PathInterpolator(0.23f, 1f, 0.32f, 1f)
                glassAnim.addUpdateListener { glass.focus = it.animatedValue as Float }
                if (has) {
                    // raza de lumina traverseaza sticla o singura data, dupa ce placa s-a ridicat
                    val sheenAnim = android.animation.ValueAnimator.ofFloat(0f, 1f)
                    sheenAnim.duration = 750
                    sheenAnim.startDelay = 90
                    sheenAnim.interpolator = PathInterpolator(0.45f, 0f, 0.2f, 1f)
                    sheenAnim.addUpdateListener { glass.sheen = it.animatedValue as Float }
                    sheenAnim.addListener(object : android.animation.AnimatorListenerAdapter() {
                        override fun onAnimationEnd(a: android.animation.Animator) {
                            glass.sheen = -1f
                        }
                    })
                    val set = android.animation.AnimatorSet()
                    set.playTogether(glassAnim, sheenAnim)
                    set.start()
                    art.tag = set
                } else {
                    glass.sheen = -1f
                    glassAnim.start()
                    art.tag = glassAnim
                }
                art.animate()
                    .scaleX(s).scaleY(s)
                    .translationZ(if (has) dp(30).toFloat() else 0f)
                    .setDuration(if (has) 260 else 200)
                    .setInterpolator(
                        if (has) PathInterpolator(0.25f, 1.25f, 0.4f, 1f) else PathInterpolator(0.23f, 1f, 0.32f, 1f)
                    )
                    .start()
                label.animate()
                    .alpha(if (has) 1f else 0f)
                    .translationY(if (has) dp(5).toFloat() else 0f)
                    .setDuration(200)
                    .start()
                if (has) {
                    val pos = vh.bindingAdapterPosition
                    if (pos >= 0 && pos < items.size) {
                        val it = items[pos]
                        if (it is AppItem) {
                            lastPkg = it.app.pkg
                            if (it.fav) shelf.show(it.app)
                        }
                        if (pos <= COLS) rv.smoothScrollToPosition(0)
                    }
                }
            }
            box.setOnClickListener {
                val app = appAt(vh.bindingAdapterPosition)
                if (app != null) launch(app, art)
            }
            box.setOnLongClickListener {
                val app = appAt(vh.bindingAdapterPosition)
                if (app != null) showMenu(app)
                true
            }
            box.setOnKeyListener { _, keyCode, event ->
                val ok = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
                if (ok && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    // apasare: sticla se lateste si se turteste, ca un strop
                    art.animate().scaleX(1.22f * 1.07f).scaleY(1.22f * 0.93f)
                        .setDuration(110).setInterpolator(PathInterpolator(0.23f, 1f, 0.32f, 1f)).start()
                    false
                } else if (ok && event.action == KeyEvent.ACTION_UP) {
                    // eliberare: revine cu un mic resort
                    art.animate().scaleX(1.22f).scaleY(1.22f)
                        .setDuration(320).setInterpolator(OvershootInterpolator(2.2f)).start()
                    false
                } else if (keyCode == KeyEvent.KEYCODE_MENU && event.action == KeyEvent.ACTION_UP) {
                    val app = appAt(vh.bindingAdapterPosition)
                    if (app != null) showMenu(app)
                    true
                } else {
                    false
                }
            }
            return vh
        }

        private fun appAt(pos: Int): AppEntry? {
            if (pos < 0 || pos >= items.size) return null
            val it = items[pos]
            return if (it is AppItem) it.app else null
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val item = items[position]
            if (item is TitleItem) {
                (holder.itemView as TextView).text = item.text.uppercase()
                return
            }
            if (item !is AppItem || holder !is AppVH) return
            val app = item.app
            holder.label.text = app.label
            val g = app.glyph
            if (g != null) holder.art.setImageBitmap(g) else holder.art.setImageDrawable(app.art)
            if (!holder.rootView.isFocused) {
                holder.art.animate().cancel()
                holder.label.animate().cancel()
                holder.art.scaleX = 1f
                holder.art.scaleY = 1f
                holder.art.translationZ = 0f
                (holder.art.tag as? android.animation.Animator)?.cancel()
                (holder.art.background as? GlassTileDrawable)?.let {
                    it.focus = 0f
                    it.sheen = -1f
                }
                holder.label.alpha = 0f
                holder.label.translationY = 0f
                holder.rootView.translationZ = 0f
            }
        }
    }

    /** Panou de "sticla" translucid desenat in spatele randului de favorite (dock). */
    inner class GlassDockDecoration : RecyclerView.ItemDecoration() {
        private val painter = LiquidGlassPainter(resources.displayMetrics.density)
        private val r = RectF()
        private val loc = IntArray(2)
        // card de sticla peste o poza: margine ingusta, refractie moderata (valorile din skill)
        // suprafata <lg-dock> de pe liquidglass.dev: alb 14%, refractie 18, bezel 0,5, franja 0,1
        private val optics = GlassOpticsParams(
            refraction = 18f, bezel = 0.5f, chroma = 0.1f, specular = 0.5f, specularWidth = 2f,
            tint = Color.argb(12, 255, 255, 255)
        )

        override fun onDraw(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
            var found = false
            var top = 0f
            var bottom = 0f
            for (i in 0 until parent.childCount) {
                val child = parent.getChildAt(i)
                val vh = parent.getChildViewHolder(child) ?: continue
                if (vh.itemViewType != T_FAV) continue
                val t = child.top + child.translationY
                val b = child.bottom + child.translationY
                if (!found) {
                    top = t
                    bottom = b
                    found = true
                } else {
                    if (t < top) top = t
                    if (b > bottom) bottom = b
                }
            }
            if (!found) return
            val inset = dp(14).toFloat()
            r.set(
                parent.paddingLeft - inset,
                top - dp(8),
                parent.width - parent.paddingRight + inset,
                bottom + dp(8)
            )
            val rad = dp(26).toFloat()
            parent.getLocationInWindow(loc)
            painter.draw(c, r, rad, optics, backdrop, loc[0] + r.left, loc[1] + r.top, 1f, 0f)
        }
    }
}
