package com.manytwo.haremote

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Viewing statistics for the current TV: Today / 7 days / 30 days. The history lives on the TV
 * and is shared by every phone running HA Remote (see [TvWatch.mergeScript]).
 */
class StatsActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var body: LinearLayout
    private lateinit var tabs: LinearLayout
    private val work = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var days = 1
    private var hist: List<Stats.Ev> = emptyList()
    private var acts: List<Triple<Long, String, Pair<String, Int>>> = emptyList()
    private var inputs: List<Controller.TvInput> = emptyList()

    private val dp get() = resources.displayMetrics.density
    private fun Int.dp() = (this * dp).toInt()
    private val cBar = Color.parseColor("#42A5F5")
    private val cOn = Color.parseColor("#4CAF50")
    private val cTrack = Color.parseColor("#33808890")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DebugLog.init(this); AdbShell.init(this)
        prefs = Prefs(this)
        title = "Statistics · " + (prefs.current()?.name ?: "TV")
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(16.dp(), 8.dp(), 16.dp(), 0) }
        tabs = LinearLayout(this)
        for ((label, d) in listOf("Today" to 1, "7 days" to 7, "30 days" to 30)) {
            tabs.addView(Button(this).apply {
                text = label; isAllCaps = false; tag = d
                setOnClickListener { days = d; show() }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        tabs.addView(Button(this).apply { text = "↻"; setOnClickListener { load() } }, LinearLayout.LayoutParams(56.dp(), ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(tabs)
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 4.dp(), 0, 32.dp()) }
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root.also { keepClearOfBars(it) })
        load()
    }

    override fun onDestroy() { super.onDestroy(); work.shutdownNow() }

    /** Bring the TV's last 24 hours into the shared history, then read it all. */
    private fun load() {
        val host = prefs.current()?.host
        body.removeAllViews()
        if (host.isNullOrBlank()) { text("No TV set up yet: add one in Settings."); return }
        text("Reading the TV's history…")
        work.execute {
            var err: Exception? = null
            val out = try {
                AdbShell(host).run(TvWatch.mergeScript() +
                    "echo @@hist; cat \$D/hist 2>/dev/null; echo @@act; cat \$D/actions 2>/dev/null; echo @@tvin; dumpsys tv_input 2>/dev/null")
            } catch (e: Exception) { DebugLog.add("STATS", "read failed: $e"); err = e; null }
            main.post {
                if (isFinishing) return@post
                val out = out?.replace("\r\n", "\n")
                if (out == null) { body.removeAllViews(); text(AdbShell.explain(err, "Couldn't reach the TV. Statistics need the TV's network debugging (see Settings).")); return@post }
                val h = out.substringAfter("@@hist\n").substringBefore("@@act\n")
                val a = out.substringAfter("@@act\n").substringBefore("@@tvin\n")
                hist = Stats.parseHistory(h.lines())
                acts = Stats.parseActions(a.lines())
                inputs = Controller.parseInputs(out.substringAfter("@@tvin\n", ""))
                show()
            }
        }
    }

    private fun show() {
        for (i in 0 until tabs.childCount) (tabs.getChildAt(i) as? Button)?.let { it.alpha = if (it.tag == days) 1f else 0.55f }
        body.removeAllViews()
        val cal = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        cal.add(Calendar.DAY_OF_MONTH, -(days - 1))
        val starts = ArrayList<Long>()
        repeat(days) { starts += cal.timeInMillis; cal.add(Calendar.DAY_OF_MONTH, 1) }
        val now = System.currentTimeMillis()
        val r = Stats.compute(hist, acts, starts.first(), now, starts, Controller.LIVE_TV_APPS)

        // Screen on
        heading("TV on: " + dur(r.onMs))
        val hm = SimpleDateFormat("HH:mm", Locale.UK)
        if (days == 1) {
            if (r.onSpans.isEmpty()) note("Not on today (as far as the history shows).")
            else note("On " + r.onSpans.joinToString(", ") { s ->
                hm.format(Date(s[0])) + "–" + if (now - s[1] < 90_000) "now" else hm.format(Date(s[1]))
            })
        } else {
            val df = SimpleDateFormat("EEE d MMM", Locale.UK)
            val max = r.days.maxOfOrNull { it.second }?.coerceAtLeast(1) ?: 1
            for ((i, dm) in r.days.withIndex().reversed()) {
                if (r.dayCover[i] < 60_000) bar(df.format(Date(dm.first)), 0, max, cOn, "no history")
                else bar(df.format(Date(dm.first)), dm.second, max, cOn)
            }
            val withData = r.dayCover.count { it >= 60_000 }.coerceAtLeast(1)
            note("Average " + dur(r.onMs / withData) + " a day" + if (withData < days) " (over the $withData days with history)" else "")
        }

        // Apps
        heading("Apps")
        if (r.apps.isEmpty()) note("Nothing yet.")
        val amax = r.apps.firstOrNull()?.second ?: 1
        for ((pkg, ms) in r.apps.take(15)) bar(if (pkg == Stats.LIVE) "Live TV / inputs" else AppNames.guess(pkg), ms, amax, cBar)

        // Inputs (live TV)
        if (r.inputs.isNotEmpty()) {
            heading("Live TV / inputs")
            val imax = r.inputs.first().second
            val devId = prefs.current()?.id ?: ""
            for ((id, ms) in r.inputs) {
                val i = inputs.firstOrNull { it.id == id }
                val label = when {
                    id.isEmpty() -> "Input not known"
                    i == null -> id.substringAfterLast('/')
                    else -> prefs.inputNote(devId, i.label).name.let { n -> if (n.isBlank()) i.label else "${i.label} ($n)" }
                }
                bar(label, ms, imax, cBar)
            }
            note("The input is known only while a phone has the remote open.")
        }

        // Remote users
        heading("Who used the remote")
        if (r.users.isEmpty()) note("No remote use recorded in this period.")
        val df2 = SimpleDateFormat(if (days == 1) "HH:mm" else "EEE d MMM, HH:mm", Locale.UK)
        for (u in r.users) {
            val top = u.actions.entries.sortedByDescending { it.value }.take(3).joinToString(", ") { "${it.key} ×${it.value}" }
            body.addView(TextView(this).apply {
                text = "${u.name}: ${u.count} presses, last ${df2.format(Date(u.last))}\n$top"
                textSize = 14f; setPadding(0, 6.dp(), 0, 6.dp())
            })
        }

        // Where the numbers come from
        heading("About these numbers")
        val since = if (r.historyFrom > 0) SimpleDateFormat("d MMM yyyy, HH:mm", Locale.UK).format(Date(r.historyFrom)) else "—"
        note("History since $since. The TV keeps only its last 24 hours, so HA Remote copies them into a shared " +
            "history on the TV whenever a phone opens the remote (and every 15 minutes while it is open). " +
            "If nobody opens it for more than a day, that time is missing." +
            if (r.gapMs > 60_000) "\nNo history for ${dur(r.gapMs)} of this period." else "")
    }

    private fun heading(s: String) = body.addView(TextView(this).apply {
        text = s; textSize = 18f; setTypeface(typeface, Typeface.BOLD); setPadding(0, 18.dp(), 0, 6.dp())
    })

    private fun note(s: String) = body.addView(TextView(this).apply { text = s; textSize = 13f; alpha = 0.75f; setPadding(0, 2.dp(), 0, 2.dp()) })

    private fun text(s: String) = body.addView(TextView(this).apply { text = s; textSize = 15f; setPadding(0, 16.dp(), 0, 0) })

    /** label · bar · time */
    private fun bar(label: String, ms: Long, max: Long, colour: Int, value: String = dur(ms)) {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, 3.dp(), 0, 3.dp()) }
        row.addView(TextView(this).apply { text = label; textSize = 14f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f))
        val track = LinearLayout(this).apply { background = GradientDrawable().apply { setColor(cTrack); cornerRadius = 4.dp().toFloat() } }
        val f = (ms.toFloat() / max.coerceAtLeast(1)).coerceIn(0f, 1f)
        track.addView(View(this).apply { background = GradientDrawable().apply { setColor(colour); cornerRadius = 4.dp().toFloat() } },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, f))
        track.addView(View(this), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f - f))
        row.addView(track, LinearLayout.LayoutParams(0, 12.dp(), 1f).apply { marginStart = 8.dp(); marginEnd = 8.dp() })
        row.addView(TextView(this).apply { text = value; textSize = 13f; gravity = Gravity.END; if (value != dur(ms)) alpha = 0.5f },
            LinearLayout.LayoutParams(78.dp(), ViewGroup.LayoutParams.WRAP_CONTENT))
        body.addView(row)
    }

    private fun dur(ms: Long): String {
        val m = ms / 60_000
        return when {
            m < 1 -> "< 1 min"
            m < 60 -> "$m min"
            else -> "${m / 60} h ${m % 60} min"
        }
    }
}
