package com.manytwo.haremote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper

/**
 * Finds Android TVs / Google TVs on the Wi-Fi: they announce "_androidtvremote2._tcp" (mDNS).
 * [found] gets (name, address) for each TV, on the main thread. Stops itself after [ms].
 */
class Discovery(context: Context, private val found: (String, String) -> Unit, private val finished: () -> Unit) {
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val main = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var active = false
    private val seen = HashSet<String>()

    private val listener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(t: String) {}
        override fun onDiscoveryStopped(t: String) {}
        override fun onStartDiscoveryFailed(t: String, e: Int) { DebugLog.add("FIND", "search failed: $e"); stop() }
        override fun onStopDiscoveryFailed(t: String, e: Int) {}
        override fun onServiceLost(s: NsdServiceInfo) {}
        override fun onServiceFound(s: NsdServiceInfo) { main.post { queue.add(s); next() } }
    }

    fun start(ms: Long = 8000) {
        active = true
        nsd.discoverServices("_androidtvremote2._tcp", NsdManager.PROTOCOL_DNS_SD, listener)
        main.postDelayed({ stop() }, ms)
    }

    fun stop() {
        if (!active) return
        active = false
        try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
        finished()
    }

    // Older Android resolves one service at a time.
    @Suppress("DEPRECATION")
    private fun next() {
        if (resolving || queue.isEmpty()) return
        resolving = true
        nsd.resolveService(queue.removeFirst(), object : NsdManager.ResolveListener {
            override fun onResolveFailed(s: NsdServiceInfo, e: Int) { main.post { resolving = false; next() } }
            override fun onServiceResolved(s: NsdServiceInfo) {
                val addr = s.host?.hostAddress
                main.post {
                    resolving = false
                    if (addr != null && seen.add(addr)) {
                        DebugLog.add("FIND", "found ${s.serviceName} at $addr")
                        found(s.serviceName, addr)
                    }
                    next()
                }
            }
        })
    }
}
