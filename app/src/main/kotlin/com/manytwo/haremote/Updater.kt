package com.manytwo.haremote

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Checks GitHub for a newer release and installs it.
 *
 * The APK is streamed straight into Android's PackageInstaller (no storage permission).
 * Android asks the user
 * to confirm (and, the first time, to allow HA Remote to install apps).
 */
object Updater {
    const val REPO = "harrowmd/android-home-assistant-remote"
    const val PAGE = "https://github.com/$REPO"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val APK = "m21haremote.apk"

    data class Release(val version: String, val notes: String, val apkUrl: String?, val pageUrl: String, val sizeBytes: Long)

    private val http = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    private val main = Handler(Looper.getMainLooper())

    /** Latest release on GitHub, on a background thread; result on the main thread. */
    fun latest(done: (Release?, String?) -> Unit) {
        Thread {
            try {
                val req = Request.Builder().url(API)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "HA-Remote").build()
                http.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) throw IllegalStateException("GitHub answered ${r.code}")
                    val o = JSONObject(r.body!!.string())
                    val assets = o.optJSONArray("assets")
                    var url: String? = null
                    var size = 0L
                    if (assets != null) for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.optString("name") == APK || (url == null && a.optString("name").endsWith(".apk"))) {
                            url = a.optString("browser_download_url"); size = a.optLong("size")
                        }
                    }
                    val rel = Release(o.optString("tag_name").removePrefix("v"), o.optString("body"), url,
                        o.optString("html_url", "$PAGE/releases"), size)
                    main.post { done(rel, null) }
                }
            } catch (e: Exception) {
                main.post { done(null, e.message ?: e.javaClass.simpleName) }
            }
        }.start()
    }

    private const val RETRY_MS = 60 * 60_000L
    /** Wait this long after the first use of the day, so the question doesn't get in the way. */
    const val AFTER_FIRST_USE_MS = 30 * 60_000L

    private fun today() = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())

    /**
     * Note the first use of the day; return how long until today's check is due
     * (0 = now, -1 = off or already done today).
     */
    fun dueIn(prefs: Prefs): Long {
        if (!prefs.autoUpdate) return -1
        val now = System.currentTimeMillis()
        val day = today()
        if (prefs.useDay != day) { prefs.useDay = day; prefs.firstUseToday = now }
        if (prefs.checkedDay == day) return -1
        var due = prefs.firstUseToday + AFTER_FIRST_USE_MS
        val retry = prefs.nextUpdateCheck          // after a failed check: not before this
        if (retry > due && retry - now <= RETRY_MS) due = retry
        return (due - now).coerceAtLeast(0)
    }

    /**
     * The daily check: at most once a day, about 30 min after the first use of the day, look for a
     * newer release and ask Install / Skip / Later. A failed check (no internet) tries again an hour
     * later. A skipped version isn't offered again.
     */
    fun autoCheck(a: Activity, prefs: Prefs) {
        if (dueIn(prefs) != 0L) return
        prefs.nextUpdateCheck = System.currentTimeMillis() + RETRY_MS
        latest { rel, err ->
            if (rel == null) { DebugLog.add("APP", "daily update check failed: $err"); return@latest }
            prefs.nextUpdateCheck = 0L
            val newer = newer(rel.version, BuildConfig.VERSION_NAME)
            DebugLog.add("APP", "daily update check: latest ${rel.version}, this ${BuildConfig.VERSION_NAME}" +
                if (newer && rel.version == prefs.skippedVersion) " (skipped by the user)" else "")
            if (!newer || rel.version == prefs.skippedVersion || rel.apkUrl == null) { prefs.checkedDay = today(); return@latest }
            if (a.isFinishing || a.isDestroyed) return@latest      // closed meanwhile: ask next time it opens
            prefs.checkedDay = today()
            android.app.AlertDialog.Builder(a)
                .setTitle("HA Remote ${rel.version} is out")
                .setMessage("You have ${BuildConfig.VERSION_NAME}.\n\n" + rel.notes.take(1200) +
                    "\n\nInstall it now?")
                .setPositiveButton("Install") { _, _ ->
                    if (!canInstall(a)) { prefs.checkedDay = ""; return@setPositiveButton }   // ask again on return
                    Toast.makeText(a, "Downloading HA Remote ${rel.version}…", Toast.LENGTH_SHORT).show()
                    install(a, rel, {}) { e ->
                        Toast.makeText(a.applicationContext, e?.let { "Update failed: $it" } ?: "Installing ${rel.version}…",
                            Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("Skip this version") { _, _ ->
                    prefs.skippedVersion = rel.version
                    DebugLog.add("APP", "update ${rel.version} skipped")
                    Toast.makeText(a, "Skipped ${rel.version}. Settings → Check for update still offers it.",
                        Toast.LENGTH_LONG).show()
                }
                .setNeutralButton("Later", null)
                .show()
        }
    }

    /** Is [a] newer than [b]? Compares "0.10.2" style numbers part by part. */
    fun newer(a: String, b: String): Boolean {
        val x = a.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val y = b.split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val p = x.getOrElse(i) { 0 }; val q = y.getOrElse(i) { 0 }
            if (p != q) return p > q
        }
        return false
    }

    /** True if Android lets HA Remote install apps; if not, opens the setting and returns false. */
    fun canInstall(a: Activity): Boolean {
        if (a.packageManager.canRequestPackageInstalls()) return true
        Toast.makeText(a, "Allow HA Remote to install updates, then tap the button again", Toast.LENGTH_LONG).show()
        a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${a.packageName}")))
        return false
    }

    /** Download the APK into an install session and commit it. [progress] gets 0-100; [done] an error or null. */
    fun install(ctx: Context, rel: Release, progress: (Int) -> Unit, done: (String?) -> Unit) {
        val url = rel.apkUrl ?: return done("This release has no APK")
        val app = ctx.applicationContext
        DebugLog.add("APP", "update: downloading ${rel.version} from $url")
        Thread {
            try {
                val installer = app.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(app.packageName)
                if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                val id = installer.createSession(params)
                installer.openSession(id).use { session ->
                    http.newCall(Request.Builder().url(url).header("User-Agent", "HA-Remote").build()).execute().use { r ->
                        if (!r.isSuccessful) throw IllegalStateException("download failed: HTTP ${r.code}")
                        val body = r.body!!
                        val total = body.contentLength().takeIf { it > 0 } ?: rel.sizeBytes
                        session.openWrite(APK, 0, total.coerceAtLeast(-1)).use { out ->
                            body.byteStream().use { input ->
                                val buf = ByteArray(64 * 1024)
                                var got = 0L; var last = -1
                                while (true) {
                                    val n = input.read(buf); if (n < 0) break
                                    out.write(buf, 0, n); got += n
                                    val pct = if (total > 0) (got * 100 / total).toInt() else 0
                                    if (pct != last) { last = pct; main.post { progress(pct) } }
                                }
                            }
                            session.fsync(out)
                        }
                    }
                    val pi = PendingIntent.getBroadcast(app, id, Intent(app, InstallReceiver::class.java),
                        PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0))
                    DebugLog.add("APP", "update: installing ${rel.version}")
                    session.commit(pi.intentSender)
                }
                main.post { done(null) }
            } catch (e: Exception) {
                DebugLog.add("APP", "update FAILED: $e")
                main.post { done(e.message ?: e.javaClass.simpleName) }
            }
        }.start()
    }
}

/** Result of an install session: asks the user to confirm if Android wants that, logs the outcome. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { ctx.startActivity(it) }
            }
            PackageInstaller.STATUS_SUCCESS -> DebugLog.add("APP", "update installed")
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                DebugLog.add("APP", "update not installed: status $status $msg")
                Toast.makeText(ctx, "Update not installed: ${msg ?: status}", Toast.LENGTH_LONG).show()
            }
        }
    }
}
