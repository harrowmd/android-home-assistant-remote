package com.manytwo.haremote

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * One thing this remote controls. Each device can be reached in several ways; the remote uses
 * the best one that works at the moment (see [Route]).
 *  - [host]: Wi-Fi address for direct control (Android TV / Google TV, paired once).
 *  - [haRemote]: Home Assistant remote.* entity (e.g. from the Android TV Remote integration).
 *  - [haMedia]: Home Assistant media_player.* entity, for "now playing" and power state.
 * Also per input: an IR code set (phone IR blaster) and a computer worked as keyboard / touchpad.
 */
data class Device(
    val id: String,
    var name: String,
    var kind: String = KIND_ANDROID_TV,
    var host: String = "",
    var fingerprint: String = "",       // TV certificate seen when paired; empty = not paired
    var haRemote: String = "",
    var haMedia: String = "",
) {
    val paired get() = host.isNotBlank() && fingerprint.isNotBlank()

    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("kind", kind)
        .put("host", host).put("fp", fingerprint).put("ha_remote", haRemote).put("ha_media", haMedia)

    companion object {
        const val KIND_ANDROID_TV = "android_tv"
        fun from(o: JSONObject) = Device(o.getString("id"), o.optString("name", "TV"), o.optString("kind", KIND_ANDROID_TV),
            o.optString("host"), o.optString("fp"), o.optString("ha_remote"), o.optString("ha_media"))
    }
}

/** How a key press reaches the device. */
enum class Route(val label: String) { DIRECT("Wi-Fi direct"), HA("via Home Assistant"), NONE("not connected") }

/** All settings live on the phone only. Nothing personal is built into the app. */
class Prefs(context: Context) {
    private val ctx = context.applicationContext
    /** For system services (the IR blaster). */
    val appContext: Context get() = ctx
    private val p = context.getSharedPreferences("remote", Context.MODE_PRIVATE)

    /**
     * The name other phones see while this one is connected to the TV. Empty = the phone's own
     * name (Settings → About phone → Device name), else its model.
     */
    var userName: String
        get() = p.getString("user_name", "")?.takeIf { it.isNotBlank() } ?: defaultUserName()
        set(v) = p.edit().putString("user_name", v.trim()).apply()

    val userNameSet get() = p.getString("user_name", "")?.isNotBlank() == true

    fun defaultUserName(): String {
        val n = try { android.provider.Settings.Global.getString(ctx.contentResolver, android.provider.Settings.Global.DEVICE_NAME) } catch (_: Exception) { null }
        return n?.takeIf { it.isNotBlank() } ?: android.os.Build.MODEL
    }

    /** A random id for this install: names this phone's card on the TV. */
    val installId: String
        get() = p.getString("install_id", null) ?: java.util.UUID.randomUUID().toString().take(12).also {
            p.edit().putString("install_id", it).apply()
        }

    /** e.g. https://home.example.com:8123 — optional: the remote works without HA too. */
    var serverUrl: String
        get() = p.getString("server", "") ?: ""
        set(v) = p.edit().putString("server", v.trim().trimEnd('/')).apply()

    /** Home Assistant long-lived access token (Profile → Security in HA). */
    var token: String
        get() = p.getString("token", "") ?: ""
        set(v) = p.edit().putString("token", v.trim()).apply()

    val haConfigured get() = serverUrl.isNotBlank() && token.isNotBlank()

    var devices: List<Device>
        get() = try {
            val a = JSONArray(p.getString("devices", "[]"))
            (0 until a.length()).map { Device.from(a.getJSONObject(it)) }
        } catch (_: Exception) { emptyList() }
        set(v) = p.edit().putString("devices", JSONArray().apply { v.forEach { put(it.toJson()) } }.toString()).apply()

    fun saveDevice(d: Device) {
        val list = devices.toMutableList()
        val i = list.indexOfFirst { it.id == d.id }
        if (i >= 0) list[i] = d else list.add(d)
        devices = list
    }

    fun deleteDevice(id: String) { devices = devices.filter { it.id != id } }

    /**
     * Your own note for one of a TV's inputs: a name ("DVD"), whether it's not in use, and the IR
     * code set ([IrBlaster.SETS]) of the device on it, controlled by this phone's IR blaster.
     */
    data class InputNote(val name: String = "", val unused: Boolean = false, val ir: String = "",
                         /** Network address of a computer on this input (running haremote-pi), worked as its keyboard / mouse. */
                         val pc: String = "")

    fun inputNote(deviceId: String, input: String): InputNote {
        val o = org.json.JSONObject(p.getString("inputs:$deviceId", "{}") ?: "{}").optJSONObject(input) ?: return InputNote()
        return InputNote(o.optString("name"), o.optBoolean("unused"), o.optString("ir"), o.optString("pc"))
    }

    fun setInputNote(deviceId: String, input: String, note: InputNote) {
        val all = org.json.JSONObject(p.getString("inputs:$deviceId", "{}") ?: "{}")
        if (note.name.isBlank() && !note.unused && note.ir.isBlank() && note.pc.isBlank()) all.remove(input)
        else all.put(input, org.json.JSONObject().put("name", note.name.trim()).put("unused", note.unused).put("ir", note.ir).put("pc", note.pc))
        p.edit().putString("inputs:$deviceId", all.toString()).apply()
    }

    var currentDevice: String
        get() = p.getString("current", "") ?: ""
        set(v) = p.edit().putString("current", v).apply()

    fun current(): Device? = devices.let { l -> l.firstOrNull { it.id == currentDevice } ?: l.firstOrNull() }

    /** The phone's own volume buttons change the TV's volume while the remote is open. */
    var volumeKeys: Boolean
        get() = p.getBoolean("volume_keys", true)
        set(v) = p.edit().putBoolean("volume_keys", v).apply()

    var irBeep: Boolean
        get() = p.getBoolean("ir_beep", true)
        set(v) = p.edit().putBoolean("ir_beep", v).apply()

    /** IR: buzz length (ms) when a key goes out by IR; 0 = no buzz. Short buzzes can't be felt on the Pilot 6. */
    var irBuzzMs: Int
        get() = p.getInt("ir_buzz_ms", 400)
        set(v) = p.edit().putInt("ir_buzz_ms", v).apply()

    /** IR: times each press is sent, 1-3 (see [IrBlaster.bursts]). */
    var irBursts: Int
        get() = p.getInt("ir_bursts", 2).coerceIn(1, 3)
        set(v) = p.edit().putInt("ir_bursts", v.coerceIn(1, 3)).apply()

    /** This phone's key for computers running haremote-pi (made once; they remember it when paired). */
    val pcKey: String
        get() = p.getString("pc_key", null) ?: java.util.UUID.randomUUID().toString().replace("-", "").also {
            p.edit().putString("pc_key", it).apply()
        }

    var vibrate: Boolean
        get() = p.getBoolean("vibrate", true)
        set(v) = p.edit().putBoolean("vibrate", v).apply()

    /** Look for a new release on GitHub by itself (at most once a day). */
    var autoUpdate: Boolean
        get() = p.getBoolean("auto_update", true)
        set(v) = p.edit().putBoolean("auto_update", v).apply()

    /** After a failed update check: not before this time (ms since 1970). */
    var nextUpdateCheck: Long
        get() = p.getLong("next_update_check", 0L)
        set(v) = p.edit().putLong("next_update_check", v).apply()

    /** The day (yyyyMMdd) the app was last opened, and when it was first opened that day. */
    var useDay: String
        get() = p.getString("use_day", "") ?: ""
        set(v) = p.edit().putString("use_day", v).apply()
    var firstUseToday: Long
        get() = p.getLong("first_use_today", 0L)
        set(v) = p.edit().putLong("first_use_today", v).apply()

    /** The day (yyyyMMdd) the daily update check last got an answer from GitHub. */
    var checkedDay: String
        get() = p.getString("checked_day", "") ?: ""
        set(v) = p.edit().putString("checked_day", v).apply()

    /** A release the user chose to skip: the daily check doesn't offer it again. */
    var skippedVersion: String
        get() = p.getString("skipped_version", "") ?: ""
        set(v) = p.edit().putString("skipped_version", v).apply()

    /** Swipe pad instead of arrow buttons. */
    var touchpad: Boolean
        get() = p.getBoolean("touchpad", false)
        set(v) = p.edit().putBoolean("touchpad", v).apply()

    /**
     * App buttons, one per line: "Name = package.name" or "Name = https://link".
     * Common TV apps to start with; change them in Settings.
     */
    var apps: String
        get() = p.getString("apps", null) ?: DEFAULT_APPS
        set(v) = p.edit().putString("apps", v.trim()).apply()

    fun appList(): List<Pair<String, String>> = apps.lines().mapNotNull { l ->
        val i = l.indexOf('=')
        if (i <= 0) null else l.substring(0, i).trim().takeIf { it.isNotEmpty() }?.let { it to l.substring(i + 1).trim() }
    }.filter { it.second.isNotEmpty() }

    companion object {
        const val DEFAULT_APPS = """YouTube = com.google.android.youtube.tv
Netflix = com.netflix.ninja
Prime Video = com.amazon.amazonvideo.livingroom
BBC iPlayer = uk.co.bbc.iplayer
Disney+ = com.disney.disneyplus
Spotify = com.spotify.tv.android
Play Store = com.android.vending"""
    }
}
