package com.manytwo.haremote

/**
 * Readable names for TV apps. The TV only gives package names over network debugging,
 * so well-known ones are named here, and the rest get a tidy guess from the package name.
 */
object AppNames {
    private val known = mapOf(
        "com.google.android.youtube.tv" to "YouTube", "com.google.android.youtube.tvmusic" to "YouTube Music",
        "com.google.android.youtube.tvkids" to "YouTube Kids", "com.netflix.ninja" to "Netflix",
        "com.amazon.amazonvideo.livingroom" to "Prime Video", "com.disney.disneyplus" to "Disney+",
        "com.spotify.tv.android" to "Spotify", "org.smarttube.stable" to "SmartTube", "org.smarttube.beta" to "SmartTube beta",
        "com.android.vending" to "Play Store", "com.android.tv.settings" to "Settings",
        "com.google.android.videos" to "Google TV", "com.google.android.play.games" to "Play Games",
        "org.videolan.vlc" to "VLC", "org.schabi.newpipe" to "NewPipe", "com.plexapp.android" to "Plex",
        "org.xbmc.kodi" to "Kodi", "com.apple.atve.androidtv.appletv" to "Apple TV", "com.wbd.stream" to "Max",
        "com.nousguide.android.rbtv" to "Red Bull TV", "com.rumble.battles" to "Rumble", "tv.wuaki.apptv" to "Rakuten TV",
        "air.ITVMobilePlayer" to "ITVX", "uk.co.freeview.bbc" to "BBC iPlayer", "uk.co.freeview.bbc_sounds" to "BBC Sounds",
        "uk.co.freeview.itv" to "ITVX (Freeview)", "uk.co.freeview.ch4_vod" to "Channel 4", "uk.co.freeview.ch5" to "My5",
        "uk.co.freeview.stv" to "STV Player", "uk.co.freeview.uktv" to "U (UKTV)", "uk.co.freeview.explore" to "Freeview Explore",
        "uk.co.freeview.onnow" to "Freeview On Now", "uk.gbnews.app" to "GB News", "bbc.iplayer.android" to "BBC iPlayer",
        "com.tcl.tv" to "TV inputs (TCL)", "com.tcl.ui_mediaCenter" to "Media player (TCL)",
        "com.tcl.waterfall.overseas" to "Streaming channels (TCL)", "com.tcl.browser" to "Browser (TCL)",
        "com.tcl.gallery" to "Gallery (TCL)", "com.tcl.dashboard" to "Dashboard (TCL)",
        "uk.co.freeview.systemdistributor" to "Freeview Play", "com.google.android.tvlauncher" to "Home screen", "com.android.systemui" to "System screens",
        "com.google.android.apps.tv.launcherx" to "Home screen",
        "com.tcl.MultiScreenInteraction_TV" to "Screen share (TCL)", "com.tcl.smartalexa" to "Alexa (TCL)",
    )
    private val filler = setOf("com", "org", "net", "uk", "co", "tv", "android", "app", "apps", "mobile", "stable",
        "livingroom", "overseas", "androidtv", "player", "play", "www", "air", "google")

    fun guess(pkg: String): String = known[pkg] ?: pkg.split('.').filter { it.lowercase() !in filler }
        .lastOrNull()?.split('_', '-')?.joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } } ?: pkg
}
