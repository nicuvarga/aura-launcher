package tv.aura.launcher

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Actualizare din aplicatie: citeste release-ul "latest" de pe GitHub, compara numarul
 * build-ului cu cel instalat, descarca APK-ul si il instaleaza prin PackageInstaller
 * (sistemul cere o confirmare pe ecran). Cheia de semnare e fixa, deci se instaleaza peste.
 */
object Updater {
    private const val RELEASE_API = "https://api.github.com/repos/nicuvarga/aura-launcher/releases/tags/latest"
    private const val ACTION_STATUS = "tv.aura.launcher.INSTALL_STATUS"
    private const val CHECK_EVERY_MS = 6 * 60 * 60 * 1000L

    class Release(val build: Int, val url: String, val size: Long)

    private val main = Handler(Looper.getMainLooper())

    fun installedBuild(ctx: Context): Int {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        return if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode.toInt() else @Suppress("DEPRECATION") pi.versionCode
    }

    /** Ultimul release publicat; null daca nu se poate citi. Ruleaza pe un fir separat. */
    private fun fetch(): Release? {
        val c = URL(RELEASE_API).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "AuraLauncher")
        try {
            if (c.responseCode != 200) return null
            val o = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val build = Regex("build\\s+(\\d+)").find(o.optString("name"))?.groupValues?.get(1)?.toIntOrNull()
                ?: return null
            val assets = o.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.optString("name").endsWith(".apk")) {
                    return Release(build, a.optString("browser_download_url"), a.optLong("size"))
                }
            }
            return null
        } finally {
            c.disconnect()
        }
    }

    /** Verifica in fundal; rezultatul ajunge pe firul principal (null = eroare de retea). */
    fun check(cb: (Release?) -> Unit) {
        thread {
            val r = try { fetch() } catch (t: Throwable) { null }
            main.post { cb(r) }
        }
    }

    /** Verificare discreta la pornire, cel mult o data la 6 ore. */
    fun checkQuietly(ctx: Context, onNewer: (Release) -> Unit) {
        val prefs = ctx.getSharedPreferences("aura_update", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong("last_check", 0L) < CHECK_EVERY_MS) return
        prefs.edit().putLong("last_check", now).apply()
        val mine = installedBuild(ctx)
        check { r -> if (r != null && r.build > mine) onNewer(r) }
    }

    /** Fara permisiunea "surse necunoscute" pentru Aura, deschidem setarea ei. */
    fun canInstall(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(ctx: Context) {
        val i = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.packageName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(i)
        } catch (t: Throwable) {
            ctx.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    /**
     * Descarca si instaleaza. progress(0..100) si done(mesaj de eroare sau null) vin pe firul principal.
     * Cand sistemul cere confirmarea, ecranul lui apare peste launcher.
     */
    fun downloadAndInstall(ctx: Context, r: Release, progress: (Int) -> Unit, done: (String?) -> Unit) {
        val app = ctx.applicationContext
        thread {
            var err: String? = null
            try {
                val pi = app.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(app.packageName)
                if (r.size > 0) params.setSize(r.size)
                val id = pi.createSession(params)
                val session = pi.openSession(id)
                try {
                    val c = URL(r.url).openConnection() as HttpURLConnection
                    c.connectTimeout = 15_000
                    c.readTimeout = 30_000
                    c.instanceFollowRedirects = true
                    c.setRequestProperty("User-Agent", "AuraLauncher")
                    if (c.responseCode != 200) throw IllegalStateException("descărcare eșuată (${c.responseCode})")
                    val total = if (c.contentLengthLong > 0) c.contentLengthLong else r.size
                    c.inputStream.use { input ->
                        session.openWrite("aura.apk", 0, if (total > 0) total else -1).use { out ->
                            val buf = ByteArray(64 * 1024)
                            var sum = 0L
                            var last = -1
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                sum += n
                                if (total > 0) {
                                    val p = (sum * 100 / total).toInt()
                                    if (p != last) {
                                        last = p
                                        main.post { progress(p) }
                                    }
                                }
                            }
                            session.fsync(out)
                        }
                    }
                    c.disconnect()
                    registerStatus(app)
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    val sender = PendingIntent.getBroadcast(
                        app, id, Intent(ACTION_STATUS).setPackage(app.packageName), flags
                    ).intentSender
                    session.commit(sender)
                } catch (t: Throwable) {
                    session.abandon()
                    throw t
                } finally {
                    session.close()
                }
            } catch (t: Throwable) {
                err = t.message ?: t.javaClass.simpleName
            }
            main.post { done(err) }
        }
    }

    private var registered = false

    /** Raspunsul instalatorului: cand cere confirmare, ii deschidem ecranul. */
    private fun registerStatus(app: Context) {
        if (registered) return
        registered = true
        val rx = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    @Suppress("DEPRECATION")
                    val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try { c.startActivity(confirm) } catch (t: Throwable) { }
                } else if (status != PackageInstaller.STATUS_SUCCESS) {
                    val msg = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "eroare $status"
                    android.widget.Toast.makeText(c, "Actualizarea nu s-a instalat: $msg", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
        val f = IntentFilter(ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(rx, f)
    }
}
