package com.manytwo.haremote

/**
 * Viewing statistics from the shared history on the TV (see [TvWatch.mergeScript]):
 * time the screen was on, time per app, time per input on live TV, and who used the remote.
 *
 * Only spans some merge covered count: if nobody opened the remote for more than a day,
 * that gap is left out (and reported) rather than guessed.
 */
object Stats {

    class Ev(val t: Long, val type: String, val arg: String)

    class UserRow(val name: String, var count: Int = 0, var last: Long = 0, val actions: HashMap<String, Int> = HashMap())

    class Result(
        val from: Long, val to: Long,
        val onMs: Long,
        /** Screen-on spans, in time order. */
        val onSpans: List<LongArray>,
        /** App package (live TV apps as [LIVE]) → ms, biggest first. */
        val apps: List<Pair<String, Long>>,
        /** Input id ("" = not known) → ms, biggest first. */
        val inputs: List<Pair<String, Long>>,
        /** Day start → screen-on ms. */
        val days: List<Pair<Long, Long>>,
        /** Per day: ms with history (same order as [days]). */
        val dayCover: List<Long>,
        val users: List<UserRow>,
        /** ms of the period with no history. */
        val gapMs: Long,
        /** Earliest time with history; 0 = none. */
        val historyFrom: Long,
    )

    const val LIVE = "@live"

    fun parseHistory(lines: List<String>): List<Ev> = lines.mapNotNull { l ->
        val f = l.trim().split(' ')
        if (f.size < 2) null else f[0].toLongOrNull()?.let { Ev(it, f[1], f.getOrElse(2) { "" }) }
    }.sortedBy { it.t }

    /** "epochsec|name|action|count" lines. */
    fun parseActions(lines: List<String>): List<Triple<Long, String, Pair<String, Int>>> = lines.mapNotNull { l ->
        val f = l.split('|')
        if (f.size < 4) null else f[0].trim().toLongOrNull()?.let { Triple(it * 1000, f[1], f[2] to (f[3].trim().toIntOrNull() ?: 1)) }
    }

    /** Merge overlapping [from, to] spans. */
    private fun union(spans: List<LongArray>): List<LongArray> {
        val out = ArrayList<LongArray>()
        for (s in spans.sortedBy { it[0] }) {
            val l = out.lastOrNull()
            if (l != null && s[0] <= l[1]) l[1] = maxOf(l[1], s[1]) else out += longArrayOf(s[0], s[1])
        }
        return out
    }

    /** Length of [a, b] that lies inside [cover]. */
    private fun covered(a: Long, b: Long, cover: List<LongArray>): Long =
        cover.sumOf { c -> maxOf(0L, minOf(b, c[1]) - maxOf(a, c[0])) }

    /** [a, b] cut to the parts inside [cover]. */
    private fun pieces(a: Long, b: Long, cover: List<LongArray>): List<LongArray> =
        cover.mapNotNull { c -> val x = maxOf(a, c[0]); val y = minOf(b, c[1]); if (y > x) longArrayOf(x, y) else null }

    fun compute(evs: List<Ev>, acts: List<Triple<Long, String, Pair<String, Int>>>, from: Long, to: Long,
                dayStarts: List<Long>, liveApps: Set<String>): Result {
        val cover = union(evs.filter { it.type == "COVER" }.mapNotNull { e -> e.arg.toLongOrNull()?.let { longArrayOf(e.t, it) } })
        val apps = HashMap<String, Long>(); val inputs = HashMap<String, Long>()
        val on = ArrayList<LongArray>()
        // Screen state is unknown until the first screen event: until then an app coming up means "on".
        var screenKnown = false
        var screen = false; var app = ""; var input = ""
        var t0 = evs.firstOrNull()?.t ?: from
        fun span(t1: Long) {
            if (!screen || t1 <= t0) return
            val a = maxOf(t0, from); val b = minOf(t1, to)
            if (b <= a) return
            for (p in pieces(a, b, cover)) {
                val ms = p[1] - p[0]
                on += p
                if (app in liveApps) { apps[LIVE] = (apps[LIVE] ?: 0) + ms; inputs[input] = (inputs[input] ?: 0) + ms }
                else if (app.isNotEmpty()) apps[app] = (apps[app] ?: 0) + ms
            }
        }
        for (e in evs) {
            if (e.type == "COVER") continue
            span(e.t); t0 = maxOf(t0, e.t)
            when (e.type) {
                "SCREEN_INTERACTIVE", "DEVICE_STARTUP" -> { screen = true; screenKnown = true }
                "SCREEN_NON_INTERACTIVE", "DEVICE_SHUTDOWN" -> { screen = false; screenKnown = true }
                // Going to standby brings up the home screen: that doesn't mean the TV is on.
                "ACTIVITY_RESUMED" -> { app = e.arg; if (!screenKnown) screen = true }
                "INPUT" -> input = e.arg
            }
        }
        span(to)
        val onSpans = union(on)
        val onMs = onSpans.sumOf { it[1] - it[0] }
        val days = dayStarts.mapIndexed { i, d ->
            val e = dayStarts.getOrElse(i + 1) { to }
            d to onSpans.sumOf { s -> maxOf(0L, minOf(e, s[1]) - maxOf(d, s[0])) }
        }
        val dayCover = dayStarts.mapIndexed { i, d -> covered(d, dayStarts.getOrElse(i + 1) { to }, cover) }
        val users = LinkedHashMap<String, UserRow>()
        for ((t, name, a) in acts) {
            if (t < from || t > to) continue
            val u = users.getOrPut(name) { UserRow(name) }
            u.count += a.second; u.last = maxOf(u.last, t)
            u.actions[a.first] = (u.actions[a.first] ?: 0) + a.second
        }
        val gap = (to - from) - covered(from, to, cover)
        return Result(from, to, onMs, onSpans,
            apps.entries.sortedByDescending { it.value }.map { it.key to it.value },
            inputs.entries.sortedByDescending { it.value }.map { it.key to it.value },
            days, dayCover, users.values.sortedByDescending { it.count }, maxOf(0, gap), cover.firstOrNull()?.get(0) ?: 0)
    }
}
