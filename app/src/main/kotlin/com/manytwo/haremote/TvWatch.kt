package com.manytwo.haremote

/** What the TV is doing, read through its network debugging. */
data class TvStatus(
    /** Package of the app in front. */
    val app: String = "",
    /** Media session state: 3 playing, 2 paused, 6 buffering, 1 stopped, 0 not reported. */
    val playState: Int = 0,
    /** "Title — Artist" if the playing app reports it. */
    val title: String = "",
    /** The app that reports the playing media. */
    val mediaApp: String = "",
    /** The input being watched (an id from the TV's input list), when on live TV. */
    val inputId: String = "",
)

/** Someone (a phone, Home Assistant, a computer…) connected to the TV. */
data class TvUser(
    val name: String,
    val ip: String,
    val me: Boolean,
    /** True if it runs HA Remote and left a name card on the TV. */
    val known: Boolean,
    /** How it is connected: "Remote link", "Network debugging", "Cast". */
    val links: List<String>,
    val model: String = "",
    val android: String = "",
    val appVersion: String = "",
    /** That phone's own route: "Wi-Fi direct", "via Home Assistant"… */
    val route: String = "",
    /** Seconds since that phone opened the remote; -1 = not known. */
    val sinceSec: Long = -1,
    val action: String = "",
    val actionAgo: Long = -1,
)

/**
 * One poll of the TV: a single shell command that leaves this phone's name card on the TV and
 * reads back the app in front, what's playing, the open connections and the other phones' cards.
 *
 * The cards are tiny text files in the TV's temp folder, one per phone, rewritten every few
 * seconds: that is how phones running HA Remote see each other's names. A card not rewritten
 * for [FRESH_SEC] means that phone has closed the remote.
 */
object TvWatch {
    const val DIR = "/data/local/tmp/haremote"
    const val FRESH_SEC = 20L
    const val PORT_REMOTE = 6466; const val PORT_PAIR = 6467; const val PORT_ADB = 5555; const val PORT_CAST = 8009

    class Card(val id: String, val name: String, val model: String, val android: String, val appVersion: String,
               val route: String, val ip: String, val sinceSec: Long, val action: String, val actionAgo: Long)

    /**
     * The TV keeps only its last 24 hours of app / screen events, so each phone merges them into
     * a shared history file on the TV now and then: the history grows as long as someone opens the
     * remote at least once a day. Lines: "<ms> <TYPE> <arg>", plus "<from ms> COVER <to ms>" for
     * the span each merge covered, and "<ms> INPUT <input id>" when a phone saw the input change.
     */
    fun mergeScript() = "D=$DIR; mkdir -p \$D 2>/dev/null; " +
        "dumpsys usagestats -c 2>/dev/null | sed -n '/Last 24 hour events/,/In-memory/p' > \$D/raw; " +
        "sed -n -E 's/.*beginTime=([0-9]+) endTime=([0-9]+).*/\\1 COVER \\2/p' \$D/raw | head -1 > \$D/new; " +
        "grep -E 'type=(ACTIVITY_RESUMED|SCREEN_INTERACTIVE|SCREEN_NON_INTERACTIVE|DEVICE_SHUTDOWN|DEVICE_STARTUP) ' \$D/raw | " +
        "sed -E 's/^ *time=([0-9]+) type=([A-Z_]+) package=([^ ]+).*/\\1 \\2 \\3/' >> \$D/new; " +
        "cat \$D/hist \$D/new 2>/dev/null | sort -u | tail -n 60000 > \$D/h2 && mv \$D/h2 \$D/hist; rm -f \$D/new \$D/raw; " +
        "tail -n 20000 \$D/actions > \$D/a2 2>/dev/null && mv \$D/a2 \$D/actions; "

    /** Log [count] remote actions by [name] (the last was [action], [agoSec] ago) in the shared actions file. */
    fun actionLine(name: String, action: String, agoSec: Long, count: Int) =
        "echo \"\$(( \$(date +%s) - $agoSec ))\"'|${clean(name)}|${clean(action)}|$count' >> \$D/actions; "

    /** Note in the history that the TV is showing [inputId]. */
    fun inputLine(inputId: String) = "echo \"\$(date +%s)000\"' INPUT ${clean(inputId).replace(" ", "")}' >> \$D/hist; "

    /** Card fields can't hold the characters the card format and the shell use. */
    private fun clean(s: String) = s.replace(Regex("""['|\\\n\r\t]"""), " ").trim().take(60)

    fun script(card: Card?, merge: Boolean = false, extra: String = ""): String {
        val sb = StringBuilder()
        if (merge) sb.append(mergeScript())
        sb.append("D=$DIR; mkdir -p \$D 2>/dev/null; ")
        sb.append(extra)
        if (card != null) {
            val f = listOf("v1", card.id, card.name, card.model, card.android, card.appVersion, card.route, card.ip,
                card.sinceSec.toString(), card.action, card.actionAgo.toString()).joinToString("|") { clean(it) }
            sb.append("echo '$f'\"|\$(date +%s)\" > \$D/${clean(card.id)}; ")
        }
        sb.append("find \$D -type f -mtime +7 -delete 2>/dev/null; ")
        sb.append("echo @@now; date +%s; ")
        sb.append("echo @@top; dumpsys activity activities 2>/dev/null | grep -m1 -E 'mResumedActivity|topResumedActivity'; ")
        sb.append("echo @@cards; cat \$D/* 2>/dev/null; ")
        sb.append("echo @@tcp; cat /proc/net/tcp /proc/net/tcp6; ")
        sb.append("echo @@media; dumpsys media_session 2>/dev/null | grep -E 'package=|active=|state=PlaybackState|metadata:'; ")
        sb.append("echo @@tvin; dumpsys tv_input 2>/dev/null | sed -n '/sessionStateMap/,\$p' | grep -m4 -E 'inputId[:=]'; ")
        sb.append("echo @@end")
        return sb.toString()
    }

    fun removeScript(id: String) = "rm -f $DIR/${clean(id)}"

    class Result(val status: TvStatus, val cards: List<Pair<Card, Long>>, val conns: Map<String, Set<Int>>)

    fun parse(out: String): Result {
        val sec = HashMap<String, MutableList<String>>()
        var cur = ""
        for (l in out.lines()) {
            if (l.startsWith("@@")) { cur = l.substring(2).trim(); sec[cur] = ArrayList() }
            else if (cur.isNotEmpty()) sec[cur]!!.add(l.trimEnd('\r'))
        }
        val now = sec["now"]?.firstOrNull()?.trim()?.toLongOrNull() ?: 0L

        val top = sec["top"]?.firstOrNull()?.let { Regex("""\s(\S+)/\S+""").find(it)?.groupValues?.get(1) } ?: ""

        // Cards: v1|id|name|model|android|appver|route|ip|since|action|actionAgo|tvtime
        val cards = ArrayList<Pair<Card, Long>>()
        for (l in sec["cards"].orEmpty()) {
            val f = l.split('|')
            if (f.size < 12 || f[0] != "v1") continue
            val age = now - (f[11].trim().toLongOrNull() ?: continue)
            if (age > FRESH_SEC) continue
            fun n(s: String) = s.toLongOrNull()?.let { if (it < 0) -1 else it + age } ?: -1
            cards += Card(f[1], f[2], f[3], f[4], f[5], f[6], f[7], n(f[8]), f[9], n(f[10])) to age
        }

        // Open connections to the TV's remote, pairing, debugging and cast ports, by client address.
        val ports = setOf(PORT_REMOTE, PORT_PAIR, PORT_ADB, PORT_CAST)
        val conns = HashMap<String, MutableSet<Int>>()
        for (l in sec["tcp"].orEmpty()) {
            val t = l.trim().split(Regex("""\s+"""))
            if (t.size < 4 || t[3] != "01") continue          // 01 = established
            val lp = t[1].substringAfter(':').toIntOrNull(16) ?: continue
            if (lp !in ports) continue
            val ip = ipOf(t[2].substringBefore(':')) ?: continue
            if (ip.startsWith("127.")) continue
            conns.getOrPut(ip) { HashSet() }.add(lp)
        }

        // Media sessions: pick the one for the app in front, else any that is playing.
        class S(val pkg: String) { var active = false; var state = 0; var desc = "" }
        val ss = ArrayList<S>()
        for (l in sec["media"].orEmpty()) {
            val x = l.trim()
            when {
                x.startsWith("package=") -> ss += S(x.removePrefix("package="))
                ss.isEmpty() -> {}
                x.startsWith("active=") -> ss.last().active = x.endsWith("true")
                x.startsWith("state=PlaybackState") -> ss.last().state = Regex("""state=(\d+)""").find(x.removePrefix("state=PlaybackState"))?.groupValues?.get(1)?.toInt() ?: 0
                x.startsWith("metadata:") -> ss.last().desc = x.substringAfter("description=", "")
            }
        }
        val m = ss.firstOrNull { it.pkg == top && it.state != 0 } ?: ss.firstOrNull { it.active && it.state == 3 }
            ?: ss.firstOrNull { it.state == 3 }
        val title = m?.desc?.split(", ")?.filter { it.isNotBlank() && it != "null" }?.joinToString(" — ") ?: ""

        val inputId = sec["tvin"].orEmpty().firstNotNullOfOrNull { Regex("""inputId[:=]\s*(\S+)""").find(it)?.groupValues?.get(1) } ?: ""

        return Result(TvStatus(top, m?.state ?: 0, title, m?.pkg ?: "", inputId), cards, conns)
    }

    /** /proc/net/tcp address (little-endian hex, IPv4 or IPv4-mapped IPv6) → "192.168.1.5". */
    private fun ipOf(hex: String): String? {
        val h = when (hex.length) {
            8 -> hex
            32 -> if (hex.startsWith("0000000000000000FFFF0000")) hex.substring(24) else return null
            else -> return null
        }
        val v = h.toLongOrNull(16) ?: return null
        return "${v and 0xFF}.${(v shr 8) and 0xFF}.${(v shr 16) and 0xFF}.${(v shr 24) and 0xFF}"
    }

    fun linkNames(ports: Set<Int>) = ports.sorted().mapNotNull {
        when (it) { PORT_REMOTE -> "Remote link"; PORT_PAIR -> "Pairing"; PORT_ADB -> "Network debugging"; PORT_CAST -> "Cast"; else -> null }
    }
}
