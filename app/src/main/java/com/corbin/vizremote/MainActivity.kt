package com.corbin.vizremote

import android.Manifest
import android.app.Activity
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowInsets
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

// ponytail: the TV presents a self-signed cert with no stable identity to pin.
// Skipping verification is the only option the hardware offers; traffic never
// leaves the LAN and carries nothing but key codes. Pin the cert if that changes.
private val TRUST_ALL = SSLContext.getInstance("TLS").apply {
    init(null, arrayOf(object : X509TrustManager {
        override fun checkClientTrusted(c: Array<java.security.cert.X509Certificate>, a: String) {}
        override fun checkServerTrusted(c: Array<java.security.cert.X509Certificate>, a: String) {}
        override fun getAcceptedIssuers() = arrayOf<java.security.cert.X509Certificate>()
    }), java.security.SecureRandom())
}

/**
 * Runs [call], once more if the connection turned out to be dead.
 *
 * Both TVs keep HTTP connections alive and Android pools them, so a socket the
 * TV dropped while idle surfaces as an EOF on the *next* command rather than on
 * the one that went quiet. Only EOFException is caught: it means the response
 * was never started, so the TV cannot have acted on the request and sending it
 * again repeats nothing. A refused or timed-out connection is a different
 * problem and still reaches the user.
 */
private fun <T> retryStale(call: () -> T): T = try {
    call()
} catch (e: java.io.EOFException) {
    call()
}

/** CODESET to CODE, lifted from pyvizio's const.py. */
val KEYS = mapOf(
    "SEEK_FWD" to (2 to 0), "SEEK_BACK" to (2 to 1), "PAUSE" to (2 to 2), "PLAY" to (2 to 3),
    "DOWN" to (3 to 0), "LEFT" to (3 to 1), "OK" to (3 to 2), "UP" to (3 to 8),
    "RIGHT" to (3 to 7), "BACK" to (4 to 0), "SMARTCAST" to (4 to 3),
    "CC_TOGGLE" to (4 to 4), "INFO" to (4 to 6), "MENU" to (4 to 8), "HOME" to (4 to 15),
    "VOL_DOWN" to (5 to 0), "VOL_UP" to (5 to 1), "MUTE_TOGGLE" to (5 to 4),
    "PIC_MODE" to (6 to 0), "PIC_SIZE" to (6 to 2), "INPUT_NEXT" to (7 to 1),
    "CH_DOWN" to (8 to 0), "CH_UP" to (8 to 1), "CH_PREV" to (8 to 2),
    "EXIT" to (9 to 0), "POW_OFF" to (11 to 0), "POW_ON" to (11 to 1),
    "POW_TOGGLE" to (11 to 2),
)

/** An app to launch, named the same way whichever brand of TV is listening. */
data class AppDef(val label: String, val brand: Int)

val APPS = listOf(
    AppDef("Netflix", 0xFFE50914.toInt()),
    AppDef("Prime Video", 0xFF00A8E1.toInt()),
    AppDef("Disney+", 0xFF0063E5.toInt()),
)

/**
 * NAME_SPACE and APP_ID candidates, tried in order.
 *
 * Source: VIZIO's app_availability_prod.json. Prime Video genuinely differs by
 * chipset (2/4 on most sets, 3/3 on several MediaTek ones) and the TV reports
 * CHIPSET as a bare integer matching none of the keys that file uses, so the
 * candidates get tried rather than looked up.
 */
val VIZIO_APPS = mapOf(
    "Netflix" to listOf(3 to "1"),
    "Prime Video" to listOf(2 to "4", 3 to "3"),
    "Disney+" to listOf(2 to "75"),
)

/** Roku channel ids. The same on every Roku. */
val ROKU_APPS = mapOf("Netflix" to "12", "Prime Video" to "13", "Disney+" to "291")

/** Roku ECP key names for the keys this remote has. */
val ROKU_KEYS = mapOf(
    "OK" to "Select", "UP" to "Up", "DOWN" to "Down", "LEFT" to "Left", "RIGHT" to "Right",
    "BACK" to "Back", "HOME" to "Home", "SMARTCAST" to "Home", "EXIT" to "Home",
    "MENU" to "Info", "INFO" to "Info",
    "VOL_UP" to "VolumeUp", "VOL_DOWN" to "VolumeDown", "MUTE_TOGGLE" to "VolumeMute",
    "CH_UP" to "ChannelUp", "CH_DOWN" to "ChannelDown",
    "PLAY" to "Play", "PAUSE" to "Play", "SEEK_FWD" to "Fwd", "SEEK_BACK" to "Rev",
    "POW_TOGGLE" to "Power",
    "SEARCH" to "Search", "ENTER" to "Enter", "BACKSPACE" to "Backspace",
)

/** A Roku changes input by keypress, so its inputs are fixed rather than read. */
val ROKU_INPUTS = listOf(
    Input("InputTuner", "TV"), Input("InputHDMI1", "HDMI-1"),
    Input("InputHDMI2", "HDMI-2"), Input("InputHDMI3", "HDMI-3"),
    Input("InputHDMI4", "HDMI-4"), Input("InputAV1", "AV"),
)

/** A TV answering on a control port, and which dialect it speaks. */
/**
 * Spoken phrases to key names.
 *
 * Insertion order is load-bearing: the first phrase contained in what was heard
 * wins, so "volume up" has to sit above "up" or it would never be reached.
 */
val VOICE = linkedMapOf(
    "volume up" to "VOL_UP", "volume down" to "VOL_DOWN",
    "turn it up" to "VOL_UP", "turn it down" to "VOL_DOWN",
    "louder" to "VOL_UP", "quieter" to "VOL_DOWN", "softer" to "VOL_DOWN",
    "mute" to "MUTE_TOGGLE",
    "pause" to "PAUSE", "stop" to "PAUSE",
    "resume" to "PLAY", "play" to "PLAY",
    "fast forward" to "SEEK_FWD", "forward" to "SEEK_FWD",
    "rewind" to "SEEK_BACK", "skip back" to "SEEK_BACK",
    "home" to "HOME", "back" to "BACK", "exit" to "EXIT",
    "menu" to "MENU", "info" to "INFO", "guide" to "INFO",
    "captions" to "CC_TOGGLE", "subtitles" to "CC_TOGGLE",
    "select" to "OK", "okay" to "OK",
    "up" to "UP", "down" to "DOWN", "left" to "LEFT", "right" to "RIGHT",
    "power" to "POW_TOGGLE", "turn off" to "POW_TOGGLE",
)

data class Found(val brand: String, val ip: String, val model: String)

/** What the remote asks of a TV, whichever brand is on the other end. */
interface Remote {
    fun key(name: String)

    /** The current input's label, and everything it could be switched to. */
    fun inputs(): Pair<String, List<Input>>
    fun setInput(id: String)
    fun launch(app: AppDef)
    fun name(): String

    /**
     * Types literal text into whatever box is open on the TV.
     *
     * Only Roku's ECP carries this; VIZIO's API has no text entry at all, so
     * the default is the honest answer rather than a silent no-op.
     */
    fun type(text: String): Unit = throw IllegalStateException("This TV cannot be typed on")

    /** Opens the TV's own search for [term]. Roku only, same as [type]. */
    fun search(term: String): Unit = throw IllegalStateException("This TV has no search")
}

/**
 * Finds SmartCast devices by probing the local /24 on the control port.
 *
 * ponytail: a flat /24 sweep rather than SSDP. SSDP means multicast, which
 * plenty of home routers and Android's own power saving drop, so the dumb
 * version is the one that actually works. Home subnets wider than /24 would
 * need a real discovery protocol.
 */
object Discovery {
    /** Roku's ECP port and VIZIO's SmartCast port. */
    val PORTS = mapOf(8060 to "roku", 7345 to "vizio")

    /** The phone's own IPv4 on a real network, or null if it has none. */
    fun localIp(): String? = NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>()
        .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress }
        ?.hostAddress

    fun scan(timeoutMs: Int = 400): List<Found> {
        val me = localIp() ?: return emptyList()
        val prefix = me.substringBeforeLast('.')
        val pool = Executors.newFixedThreadPool(64)
        val hits = CopyOnWriteArrayList<Found>()
        for (i in 1..254) {
            val ip = "$prefix.$i"
            pool.execute {
                for ((port, brand) in PORTS) {
                    try {
                        Socket().use { it.connect(InetSocketAddress(ip, port), timeoutMs) }
                    } catch (_: Exception) {
                        continue        // nothing listening there
                    }
                    try {
                        // An open port proves nothing; only a real reply does.
                        hits += identify(brand, ip)
                        break
                    } catch (_: Exception) {
                        // something else of ours happens to use that port
                    }
                }
            }
        }
        pool.shutdown()
        pool.awaitTermination(25, TimeUnit.SECONDS)
        return hits.sortedBy { it.ip }
    }

    /** Ask one typed-in address which dialect it speaks. */
    fun probe(ip: String): Found =
        runCatching { identify("roku", ip) }.getOrElse { identify("vizio", ip) }

    /** Ask one address what it is, in the dialect its port implies. */
    fun identify(brand: String, ip: String): Found = when (brand) {
        "roku" -> Found(brand, ip, RokuTv(ip).name())
        else -> Found(
            brand, ip,
            VizioTv(ip, null).call("/state/device/deviceinfo", null, "GET")
                .getJSONArray("ITEMS").getJSONObject(0).getJSONObject("VALUE")
                .optString("MODEL_NAME", "VIZIO")
        )
    }
}

/** The TV reads back a user label ("HDMI-1") but only accepts [cname] ("hdmi1") when set. */
data class Input(val cname: String, val label: String)

/**
 * One node of the TV's own settings tree.
 *
 * VIZIO ships a self-describing menu: [type] names the widget to draw, so the
 * phone can render the whole tree without knowing what any of it means.
 */
data class Setting(
    val cname: String, val type: String, val label: String,
    val value: String?, val hash: Long,
)

/** Node types worth asking the static tree about: their range or their choices. */
val WIDGETS = setOf("T_VALUE_V1", "T_VALUE_ABS_V1", "T_LIST_V1", "T_LIST_X_V1")

/**
 * What belongs on the first screen of the panel: what you reach for mid-show.
 *
 * Parent paths rather than full ones, so each is a single GET. A parent this
 * TV does not have is skipped, which is why the sleep timer is listed twice.
 */
val FAVORITES = listOf(
    "/audio" to listOf("volume", "mute"),
    "/picture" to listOf("picture_mode", "backlight"),
    "/system/timers" to listOf("sleep_timer"),
    "/timers" to listOf("sleep_timer"),
)

class VizioTv(private val ip: String, private val token: String?) : Remote {

    fun call(path: String, body: String?, method: String): JSONObject =
        retryStale { callOnce(path, body, method) }

    private fun callOnce(path: String, body: String?, method: String): JSONObject {
        val c = URL("https://$ip:7345$path").openConnection() as HttpsURLConnection
        c.sslSocketFactory = TRUST_ALL.socketFactory
        c.setHostnameVerifier { _, _ -> true }
        c.requestMethod = method
        c.connectTimeout = 6000
        c.readTimeout = 8000
        c.setRequestProperty("Content-Type", "application/json")
        token?.let { c.setRequestProperty("AUTH", it) }
        if (body != null) {
            c.doOutput = true
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        return try {
            val s = (if (c.responseCode in 200..299) c.inputStream else c.errorStream)
                .bufferedReader().use(BufferedReader::readText)
            val json = JSONObject(s)
            // Say what happened. Without this the caller trips over a missing
            // field and reports a JSON parse error instead of the real cause.
            when (json.optJSONObject("STATUS")?.optString("RESULT")) {
                "REQUIRES_PAIRING" ->
                    throw IllegalStateException("Not paired any more. Tap to pair again.")
                "BLOCKED" ->
                    throw IllegalStateException("The TV refused that. Another remote may be pairing.")
                "URI_NOT_FOUND" ->
                    throw IllegalStateException("This TV does not support that ($path).")
            }
            json
        } finally {
            c.disconnect()
        }
    }

    override fun key(name: String) {
        val (cs, cd) = KEYS.getValue(name)
        val b = """{"KEYLIST":[{"CODESET":$cs,"CODE":$cd,"ACTION":"KEYPRESS"}]}"""
        val r = call("/key_command/", b, "PUT")
        require(r.getJSONObject("STATUS").getString("RESULT") == "SUCCESS") { "TV refused $name" }
    }

    private fun currentInput(): Pair<String, Long> {
        val it = call("/menu_native/dynamic/tv_settings/devices/current_input", null, "GET")
            .getJSONArray("ITEMS").getJSONObject(0)
        return it.getString("VALUE") to it.getLong("HASHVAL")
    }

    override fun inputs(): Pair<String, List<Input>> {
        val cur = currentInput().first
        val arr = call("/menu_native/dynamic/tv_settings/devices/name_input", null, "GET")
            .getJSONArray("ITEMS")
        val list = (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val cname = o.optString("CNAME").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val label = o.optJSONObject("VALUE")?.optString("NAME")?.takeIf { it.isNotEmpty() }
                ?: o.optString("NAME")
            Input(cname, label)
        }
        return cur to list
    }

    override fun launch(app: AppDef) {
        val tries = VIZIO_APPS[app.label]
            ?: throw IllegalStateException("No VIZIO id for ${app.label}")
        val memo = "$ip/${app.label}"
        // Put whatever worked here before at the front: ruling out a wrong
        // candidate costs seconds, and a TV does not change chipset.
        val order = learned[memo]?.let { w -> listOf(w) + (tries - w) } ?: tries

        var last = "no response"
        for (candidate in order) {
            val (ns, id) = candidate
            val r = call(
                "/app/launch",
                """{"VALUE":{"MESSAGE":null,"NAME_SPACE":$ns,"APP_ID":"$id"}}""", "PUT"
            )
            val res = r.optJSONObject("STATUS")?.optString("RESULT") ?: ""
            if (!res.equals("SUCCESS", true)) {
                last = res.ifEmpty { "no status" }
                continue
            }
            if (tries.size == 1) return

            // The TV answers SUCCESS for a namespace it does not actually
            // carry, so ask what is on screen rather than believe it. A cold
            // app takes a few seconds to appear, so watch for it instead of
            // looking once: a single early glance reads as failure and moves
            // on while the app is still starting.
            repeat(9) {
                Thread.sleep(600)
                val now = running() ?: return   // this TV will not say; trust it
                if (now == candidate) {
                    learned[memo] = candidate
                    return
                }
            }
            last = "the TV said yes but did not open it"
        }
        throw IllegalStateException("${app.label}: $last")
    }

    /** What is on screen now, or null if this TV will not say. */
    private fun running(): Pair<Int, String>? = runCatching {
        val v = call("/app/current", null, "GET").getJSONObject("ITEM").getJSONObject("VALUE")
        v.getInt("NAME_SPACE") to v.getString("APP_ID")
    }.getOrNull()

    companion object {
        /** The payload that actually opened an app, per TV and app name. */
        private val learned = java.util.Collections.synchronizedMap(
            mutableMapOf<String, Pair<Int, String>>()
        )
    }

    override fun setInput(cname: String) {
        val (_, hash) = currentInput()
        val r = call(
            "/menu_native/dynamic/tv_settings/devices/current_input",
            """{"REQUEST":"MODIFY","HASHVAL":$hash,"VALUE":"$cname"}""", "PUT"
        )
        val result = r.getJSONObject("STATUS").getString("RESULT")
        require(result == "SUCCESS") { "input $cname: $result" }
    }

    /** The live settings under [path], e.g. "/audio". Read-only; the TV shows nothing. */
    fun settings(path: String): List<Setting> {
        val arr = call("/menu_native/dynamic/tv_settings$path", null, "GET")
            .optJSONArray("ITEMS") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val cname = o.optString("CNAME").ifEmpty { return@mapNotNull null }
            Setting(
                cname, o.optString("TYPE"), o.optString("NAME").ifEmpty { cname },
                o.opt("VALUE")?.toString(), o.optLong("HASHVAL"),
            )
        }
    }

    /**
     * The static description of a node: a list's ELEMENTS, a slider's bounds.
     *
     * Null rather than an exception when the TV will not say, because a widget
     * we cannot describe should go quiet, not take the whole screen down.
     */
    fun meta(path: String): JSONObject? = runCatching {
        call("/menu_native/static/tv_settings$path", null, "GET")
            .getJSONArray("ITEMS").getJSONObject(0)
    }.getOrNull()

    /** The picture modes this TV offers, which the settings tree will not name. */
    fun pictureModes(): List<String> {
        val a = call("/state/device/deviceinfo", null, "GET")
            .getJSONArray("ITEMS").getJSONObject(0).getJSONObject("VALUE")
            .optJSONArray("SYSTEM_PICTURE_MODES") ?: return emptyList()
        return (0 until a.length()).map { a.getString(it) }
    }

    /** Writes one node. [value] is a number for sliders, a string for lists. */
    fun put(path: String, hash: Long, value: Any) {
        val v = if (value is String) JSONObject.quote(value) else value
        val r = call(
            "/menu_native/dynamic/tv_settings$path",
            """{"REQUEST":"MODIFY","HASHVAL":$hash,"VALUE":$v}""", "PUT"
        )
        val result = r.getJSONObject("STATUS").getString("RESULT")
        require(result == "SUCCESS") { "$path: $result" }
    }

    /** The TV's own friendly name, e.g. "Living Room". */
    override fun name(): String = call("/state/device/deviceinfo", null, "GET")
        .getJSONArray("ITEMS").getJSONObject(0).getJSONObject("VALUE")
        .optString("CAST_NAME").ifEmpty { "Remote" }

    fun pairStart(deviceId: String, deviceName: String): Long = call(
        "/pairing/start",
        """{"DEVICE_ID":"$deviceId","DEVICE_NAME":"$deviceName"}""", "PUT"
    ).getJSONObject("ITEM").getLong("PAIRING_REQ_TOKEN")

    fun pairFinish(pin: String, reqToken: Long, deviceId: String): String = call(
        "/pairing/pair",
        """{"DEVICE_ID":"$deviceId","CHALLENGE_TYPE":1,"RESPONSE_VALUE":"$pin","PAIRING_REQ_TOKEN":$reqToken}""",
        "PUT"
    ).getJSONObject("ITEM").getString("AUTH_TOKEN")
}

/**
 * A Roku TV over ECP: plain HTTP on port 8060, no pairing and no auth.
 *
 * Some sets ship with "Control by mobile apps" set to Limited, which answers
 * key presses with 403 while still answering device-info. Nothing here can work
 * around that, so it names the setting to change instead.
 */
class RokuTv(private val ip: String) : Remote {

    private fun http(path: String, method: String): String =
        retryStale { httpOnce(path, method) }

    private fun httpOnce(path: String, method: String): String {
        val c = (URL("http://$ip:8060$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 4000
            readTimeout = 6000
            if (method == "POST") {
                doOutput = true
                setFixedLengthStreamingMode(0)
            }
        }
        return try {
            if (method == "POST") c.outputStream.use { }
            when (val code = c.responseCode) {
                // Not detectable in advance: a Roku in this state still
                // reports ecp-setting-mode as "enabled" in its device info.
                403 -> throw IllegalStateException(
                    "This Roku only allows limited control. On the TV: Settings, " +
                        "System, Advanced system settings, Control by mobile apps, " +
                        "Network access, Permissive. Default is not enough."
                )
                in 200..299 -> c.inputStream.bufferedReader().use(BufferedReader::readText)
                else -> throw IllegalStateException("The Roku answered $code")
            }
        } finally {
            c.disconnect()
        }
    }

    // ponytail: one tag out of a short, flat reply. A pull parser would be more
    // code for no gain; switch if Roku ever nests these.
    private fun tag(xml: String, name: String) =
        Regex("<$name[^>]*>(.*?)</$name>").find(xml)?.groupValues?.get(1)?.trim()
            ?.takeIf { it.isNotEmpty() }

    override fun key(name: String) {
        val k = ROKU_KEYS[name] ?: throw IllegalStateException("A Roku has no $name key")
        http("/keypress/$k", "POST")
    }

    /** A Roku will not say which input is showing, so none is marked current. */
    override fun inputs() = "" to ROKU_INPUTS

    override fun setInput(id: String) {
        http("/keypress/$id", "POST")
    }

    override fun launch(app: AppDef) {
        val id = ROKU_APPS[app.label]
            ?: throw IllegalStateException("No Roku id for ${app.label}")
        http("/launch/$id", "POST")
    }

    override fun name(): String {
        val xml = http("/query/device-info", "GET")
        return tag(xml, "user-device-name") ?: tag(xml, "friendly-device-name") ?: "Roku"
    }

    /**
     * ponytail: one POST per character, which is what ECP offers. A ten-letter
     * title is ten round trips on a LAN, so it lands faster than it reads; batch
     * only if Roku ever ships a bulk endpoint.
     */
    override fun type(text: String) {
        for (ch in text) http("/keypress/${lit(ch)}", "POST")
    }

    /** ECP wants the character after Lit_ percent-encoded as UTF-8. */
    private fun lit(ch: Char): String =
        if (ch.code < 128 && ch.isLetterOrDigit()) "Lit_" + ch
        else "Lit_" + ch.toString().toByteArray(Charsets.UTF_8)
            .joinToString("") { "%%%02X".format(it.toInt() and 0xFF) }

    override fun search(term: String) {
        // Deliberately no launch=true: showing results is helpful, starting
        // playback by itself is not, least of all from another room.
        http("/search/browse?keyword=" + URLEncoder.encode(term, "UTF-8"), "POST")
    }
}

/** A TV this phone knows how to reach. */
data class Saved(
    val brand: String, val ip: String, val label: String, val token: String?
) {
    fun remote(): Remote = if (brand == "roku") RokuTv(ip) else VizioTv(ip, token)

    fun json(): JSONObject = JSONObject()
        .put("brand", brand).put("ip", ip).put("label", label).put("token", token)

    companion object {
        fun of(o: JSONObject) = Saved(
            o.optString("brand", "vizio"),
            o.getString("ip"),
            o.optString("label", "TV"),
            o.optString("token").takeIf { it.isNotEmpty() }
        )
    }
}

fun vizPrefs(ctx: Context): android.content.SharedPreferences =
    ctx.getSharedPreferences("viz", Context.MODE_PRIVATE)

/**
 * Every TV this phone has been set up with.
 *
 * Top-level rather than a method, because the home screen widget needs the same
 * list and runs in a receiver with no activity anywhere near it.
 */
fun savedTvs(ctx: Context): List<Saved> {
    val raw = vizPrefs(ctx).getString("tvs", null)
        // Carry forward the single TV that versions before 1.5 stored flat.
        ?: return listOfNotNull(
            vizPrefs(ctx).getString("ip", null)?.let {
                Saved("vizio", it, "TV", vizPrefs(ctx).getString("token", null))
            }
        )
    val arr = JSONArray(raw)
    return (0 until arr.length()).map { Saved.of(arr.getJSONObject(it)) }
}

/** The TV the app is pointed at, or null when none is set up. */
fun currentTv(ctx: Context): Saved? {
    val list = savedTvs(ctx)
    val pick = vizPrefs(ctx).getString("current", null)
    return list.firstOrNull { it.ip == pick } ?: list.firstOrNull()
}

/**
 * The palette. A dark living room lit by a screen: layered blue-greys rather
 * than black, so raised controls read by their own edge instead of by contrast.
 */
object Ink {
    const val VOID = 0xFF080A0F.toInt()      // background
    const val SLATE = 0xFF11151D.toInt()     // control face
    const val RAISED = 0xFF1A2029.toInt()    // control face, lifted
    const val EDGE = 0xFF2B3440.toInt()      // hairline
    const val TEXT = 0xFFE6EAF2.toInt()
    const val MUTED = 0xFF6B7687.toInt()
    const val LIVE = 0xFF59D0E8.toInt()      // connected, current
    const val HOT = 0xFFFF5A6E.toInt()       // power, failure
}

private fun medium() = Typeface.create("sans-serif-medium", Typeface.NORMAL)
private fun light() = Typeface.create("sans-serif-light", Typeface.NORMAL)

/**
 * The navigation ring: the one control you should be able to find without
 * looking. A press lights its sector and fades out, which is the only motion
 * in the app that is not a direct consequence of your thumb.
 */
class NavRing(ctx: Context, private val onKey: (String) -> Unit) : View(ctx) {

    private val d = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * d
        color = Ink.EDGE
    }
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ink.TEXT }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ink.TEXT
        textAlign = Paint.Align.CENTER
        textSize = 16f * d
        typeface = medium()
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var lit: String? = null
    private var glow = 0f
    private var anim: ValueAnimator? = null

    // Dragging the ring scrolls. A row fourteen tiles deep becomes one stroke of
    // the thumb instead of fourteen taps, which is the whole reason to be holding
    // a phone rather than a remote.
    private val step = 26f * d
    private var fromX = 0f
    private var fromY = 0f
    private var lastRepeat = 0L
    private var dragged = false
    private var downKey: String? = null

    // Sector centres start at 12 o'clock and run clockwise.
    private val sectors = listOf(
        "UP" to -135f, "RIGHT" to -45f, "DOWN" to 45f, "LEFT" to 135f
    )

    init {
        contentDescription = "Navigation pad. Up, down, left, right, and OK in the centre."
        isHapticFeedbackEnabled = true
    }

    private val cx get() = width / 2f
    private val cy get() = height / 2f
    private val rOuter get() = min(width, height) / 2f - 1f * d
    private val rInner get() = rOuter * 0.40f

    override fun onDraw(c: Canvas) {
        val ro = rOuter
        val ri = rInner

        // Face: a shallow top-to-bottom gradient reads as a raised surface.
        fill.shader = LinearGradient(
            0f, cy - ro, 0f, cy + ro, Ink.RAISED, Ink.SLATE, Shader.TileMode.CLAMP
        )
        c.drawCircle(cx, cy, ro, fill)
        fill.shader = null

        lit?.let { key ->
            // OK is lit by the centre circle below, not by a ring sector.
            val start = sectors.firstOrNull { it.first == key }?.second ?: return@let
            glowPaint.color = Color.argb(
                (70 * glow).toInt(),
                Color.red(Ink.LIVE), Color.green(Ink.LIVE), Color.blue(Ink.LIVE)
            )
            c.drawPath(sector(start, 90f, ri, ro), glowPaint)
        }

        c.drawCircle(cx, cy, ro, stroke)

        // Faint dividers so the four zones are legible at a glance.
        stroke.alpha = 90
        for (deg in listOf(45f, 135f, 225f, 315f)) {
            val r = Math.toRadians(deg.toDouble())
            c.drawLine(
                cx + (ri * Math.cos(r)).toFloat(), cy + (ri * Math.sin(r)).toFloat(),
                cx + (ro * Math.cos(r)).toFloat(), cy + (ro * Math.sin(r)).toFloat(), stroke
            )
        }
        stroke.alpha = 255

        val mid = (ri + ro) / 2f
        arrow(c, cx, cy - mid, 0f)
        arrow(c, cx + mid, cy, 90f)
        arrow(c, cx, cy + mid, 180f)
        arrow(c, cx - mid, cy, 270f)

        // Centre: lifted, so OK sits proud of the ring.
        fill.color = Ink.RAISED
        c.drawCircle(cx, cy, ri, fill)
        if (lit == "OK") {
            glowPaint.color = Color.argb(
                (70 * glow).toInt(),
                Color.red(Ink.LIVE), Color.green(Ink.LIVE), Color.blue(Ink.LIVE)
            )
            c.drawCircle(cx, cy, ri, glowPaint)
        }
        c.drawCircle(cx, cy, ri, stroke)
        c.drawText("OK", cx, cy + label.textSize / 3f, label)
    }

    /** A filled triangle pointing away from the centre, rotated [deg] clockwise. */
    private fun arrow(c: Canvas, x: Float, y: Float, deg: Float) {
        val s = 8.5f * d
        val p = Path().apply {
            moveTo(0f, -s)
            lineTo(s * 0.86f, s * 0.6f)
            lineTo(-s * 0.86f, s * 0.6f)
            close()
        }
        c.save()
        c.translate(x, y)
        c.rotate(deg)
        c.drawPath(p, glyph)
        c.restore()
    }

    private fun sector(start: Float, sweep: Float, ri: Float, ro: Float) = Path().apply {
        arcTo(RectF(cx - ro, cy - ro, cx + ro, cy + ro), start, sweep)
        arcTo(RectF(cx - ri, cy - ri, cx + ri, cy + ri), start + sweep, -sweep)
        close()
    }

    private fun hit(x: Float, y: Float): String? {
        val dist = hypot(x - cx, y - cy)
        if (dist > rOuter) return null
        if (dist < rInner) return "OK"
        val deg = Math.toDegrees(atan2(y - cy, x - cx).toDouble()).toFloat()
        return when {
            deg >= -135f && deg < -45f -> "UP"
            deg >= -45f && deg < 45f -> "RIGHT"
            deg >= 45f && deg < 135f -> "DOWN"
            else -> "LEFT"
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val key = hit(e.x, e.y) ?: return false
                downKey = key
                fromX = e.x
                fromY = e.y
                dragged = false
                lit = key
                glow = 1f
                anim?.cancel()
                invalidate()
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                // Nothing is sent yet. The sector lights at once, which is what
                // the eye reads as response, but a press that turned out to be
                // the start of a drag would already have moved the TV the wrong
                // way. Every other control in this app fires on release too.
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - fromX
                val dy = e.y - fromY
                if (hypot(dx, dy) < step) return true
                fromX = e.x
                fromY = e.y
                // The dominant axis wins, so a sloppy diagonal scrolls one way
                // instead of alternating between two.
                val key = if (abs(dx) > abs(dy)) {
                    if (dx > 0) "RIGHT" else "LEFT"
                } else {
                    if (dy > 0) "DOWN" else "UP"
                }
                // A TV cannot keep up with a fast thumb, and queued presses would
                // outlive the gesture and overshoot what you aimed at. Dropping
                // them beats arriving late.
                // Only a valve against pathological input: travel is the real
                // limiter, since the ring is only so wide.
                val now = SystemClock.uptimeMillis()
                if (now - lastRepeat < 40) return true
                lastRepeat = now
                dragged = true
                lit = key
                glow = 1f
                anim?.cancel()
                invalidate()
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onKey(key)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                anim?.cancel()
                anim = ValueAnimator.ofFloat(glow, 0f).apply {
                    duration = 260
                    addUpdateListener { glow = it.animatedValue as Float; invalidate() }
                    start()
                }
                // A drag has already sent its presses; a tap sends one now.
                // A cancel (the parent took the gesture) sends nothing.
                if (e.actionMasked == MotionEvent.ACTION_UP) {
                    if (!dragged) downKey?.let { onKey(it) }
                    performClick()
                }
                downKey = null
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    override fun performClick(): Boolean = super.performClick()
}

/**
 * A volume or channel rocker: tall, so it is distinguishable from the ring by
 * silhouette alone. Pressing a half lights that half only.
 */
class Rocker(
    ctx: Context,
    private val caption: String,
    private val upKey: String,
    private val downKey: String,
    private val onKey: (String) -> Unit,
) : View(ctx) {

    private val d = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * d
        color = Ink.EDGE
    }
    private val sign = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ink.TEXT
        textAlign = Paint.Align.CENTER
        textSize = 22f * d
        typeface = light()
    }
    private val cap = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ink.MUTED
        textAlign = Paint.Align.CENTER
        textSize = 11f * d
        typeface = medium()
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var litTop: Boolean? = null
    private var glow = 0f
    private var anim: ValueAnimator? = null

    init {
        contentDescription = "$caption up and down"
        isHapticFeedbackEnabled = true
    }

    override fun onDraw(c: Canvas) {
        val r = width / 2f
        val box = RectF(0.5f * d, 0.5f * d, width - 0.5f * d, height - 0.5f * d)
        fill.shader = LinearGradient(
            0f, 0f, 0f, height.toFloat(), Ink.RAISED, Ink.SLATE, Shader.TileMode.CLAMP
        )
        c.drawRoundRect(box, r, r, fill)
        fill.shader = null

        litTop?.let { top ->
            c.save()
            if (top) c.clipRect(0f, 0f, width.toFloat(), height / 2f)
            else c.clipRect(0f, height / 2f, width.toFloat(), height.toFloat())
            glowPaint.color = Color.argb(
                (70 * glow).toInt(),
                Color.red(Ink.LIVE), Color.green(Ink.LIVE), Color.blue(Ink.LIVE)
            )
            c.drawRoundRect(box, r, r, glowPaint)
            c.restore()
        }

        c.drawRoundRect(box, r, r, stroke)

        c.drawText("+", width / 2f, height * 0.22f + sign.textSize / 3f, sign)
        c.drawText("−", width / 2f, height * 0.80f + sign.textSize / 3f, sign)
        c.drawText(caption, width / 2f, height / 2f + cap.textSize / 3f, cap)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val top = e.y < height / 2f
                litTop = top
                glow = 1f
                anim?.cancel()
                invalidate()
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onKey(if (top) upKey else downKey)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                anim?.cancel()
                anim = ValueAnimator.ofFloat(glow, 0f).apply {
                    duration = 260
                    addUpdateListener { glow = it.animatedValue as Float; invalidate() }
                    start()
                }
                if (e.actionMasked == MotionEvent.ACTION_UP) performClick()
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    override fun performClick(): Boolean = super.performClick()
}

class MainActivity : Activity() {

    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var title: TextView
    private lateinit var statusDot: View
    private lateinit var note: TextView
    private lateinit var inputRow: LinearLayout
    private lateinit var rokuRow: LinearLayout
    private lateinit var remoteBody: LinearLayout
    private lateinit var panelBody: LinearLayout
    private lateinit var tabs: LinearLayout
    private var speech: SpeechRecognizer? = null
    private var listening = false
    private var cancelling = false
    private var remote: Remote? = null
    private var current: Saved? = null

    private fun prefs() = vizPrefs(this)

    private fun saved(): List<Saved> = savedTvs(this)

    private fun store(list: List<Saved>, currentIp: String?) {
        val arr = JSONArray().apply { list.forEach { put(it.json()) } }
        prefs().edit()
            .putString("tvs", arr.toString())
            .putString("current", currentIp)
            .remove("ip").remove("token")   // the old flat pair, now folded in
            .apply()
        // The widget shows the TV's name and sends to its address, so it is
        // wrong until it is told.
        RemoteWidget.refresh(this)
    }

    /**
     * This install's identity to the TV, generated once and kept.
     *
     * The TV stores one token per DEVICE_ID, so a fixed string means pairing a
     * second phone silently revokes the first one's token. Per-install ids let
     * a household keep several remotes paired at the same time.
     */
    private fun deviceId(): String = prefs().getString("device_id", null)
        ?: ("vizremote-" + UUID.randomUUID().toString().take(8)).also {
            prefs().edit().putString("device_id", it).apply()
        }
    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    /** Runs [work] off the main thread; reports failures instead of swallowing them. */
    private fun bg(work: (Remote) -> Unit) {
        val t = remote ?: return toast("Not set up yet")
        io.execute {
            try {
                work(t)
            } catch (e: Exception) {
                Log.e("VizRemote", "request failed", e)
                val label = current?.label ?: "the TV"
                val msg = when (e) {
                    is java.net.ConnectException,
                    is java.net.SocketTimeoutException,
                    is java.net.NoRouteToHostException,
                    is java.net.UnknownHostException ->
                        "Can't reach $label. Is this phone on the same Wi-Fi?"
                    else -> e.message ?: "That did not reach $label"
                }
                ui.post { fail(msg) }
            }
        }
    }

    /** Reports [m], and offers the way out of it when there is one. */
    private fun fail(m: String) {
        say(
            m, Ink.HOT,
            when {
                m.contains("paired", true) -> ({ setupDialog() })
                m.contains("reach", true) -> ({ relocate() })
                else -> null
            }
        )
        statusDot.background = dot(Ink.HOT)
    }

    /**
     * The TV stopped answering where we left it, so look for it again.
     *
     * A pairing token belongs to this install rather than to an address, so it
     * survives the TV landing on a different one after a DHCP lease expires.
     */
    private fun relocate() {
        val tv = current ?: return setupDialog()
        say("Looking for ${tv.label}...", Ink.MUTED)
        io.execute {
            val others = saved().filterNot { it.ip == tv.ip }.map { it.ip }
            val hit = runCatching {
                Discovery.scan().firstOrNull { it.brand == tv.brand && it.ip !in others }
            }.getOrNull()
            ui.post {
                if (hit == null) {
                    say(
                        "Still cannot find ${tv.label}. Check the TV is on, and that " +
                            "this phone is on the same Wi-Fi.", Ink.HOT, { relocate() }
                    )
                    return@post
                }
                keep(tv.copy(ip = hit.ip))
                if (hit.ip != tv.ip) toast("Moved to ${hit.ip}")
                load()
            }
        }
    }

    /** The footer: a sentence, and when [action] is given, a thing you can press. */
    private fun say(text: String, color: Int, action: (() -> Unit)? = null) {
        note.text = text
        note.setTextColor(color)
        note.isClickable = action != null
        note.setOnClickListener { action?.invoke() }
        note.background = if (action != null) GradientDrawable().apply {
            cornerRadius = dp(22).toFloat()
            setColor(Ink.SLATE)
            setStroke(dp(1), Ink.EDGE)
        } else null
        note.setPadding(dp(18), dp(12), dp(18), dp(12))
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    /**
     * Turns what was heard into something the TV understands.
     *
     * Deliberately dumb matching rather than a grammar: across a room, people say
     * "pause it" and "can you pause", and a substring covers both.
     */
    private fun obey(said: String) {
        val s = said.lowercase().trim()
        // "prime video" and "disney+" are not what anyone says out loud.
        val app = APPS.firstOrNull { s.contains(it.label.lowercase().substringBefore(' ').trim('+')) }
        val phrase = VOICE.keys.firstOrNull { s.contains(it) }
        val opener = listOf("open ", "watch ", "launch ", "start ").any { s.startsWith(it) }

        fun open(a: AppDef) {
            say("Opening ${a.label}", Ink.LIVE)
            bg { it.launch(a) }
        }
        when {
            s.startsWith("search ") || s.startsWith("find ") -> {
                val term = s.substringAfter(' ').trim()
                say("Searching the TV for \"$term\"", Ink.LIVE)
                bg { it.search(term) }
            }
            // "open netflix" before any command word, so the verb does not win.
            opener && app != null -> open(app)
            // A command beats a bare app name: "pause netflix" means pause, not
            // start Netflix over again.
            phrase != null -> {
                say("\"$said\"", Ink.LIVE)
                bg { it.key(VOICE.getValue(phrase)) }
            }
            app != null -> open(app)
            else -> say("No command in \"$said\"", Ink.MUTED)
        }
    }

    /**
     * Listens for one command, on this phone only.
     *
     * The cloud recognizer would be easier and works on every device, but this
     * app has never sent anything beyond the LAN and voice is not where that
     * should change. Where on-device speech is missing, voice stays off.
     */
    private fun listen() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 7)
            return
        }
        if (Build.VERSION.SDK_INT < 31) {
            return say("Voice needs Android 12 or newer.", Ink.MUTED)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            !SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        ) {
            return say(
                "This phone has no offline speech, and this app will not send " +
                    "your voice to the cloud.", Ink.MUTED
            )
        }
        // Tapping again while it is listening stops it, which is what the
        // button looks like it should do.
        if (listening) {
            listening = false
            // cancel() reports itself as ERROR_CLIENT a moment later, which
            // would overwrite this with a failure the user caused on purpose.
            cancelling = true
            speech?.cancel()
            return say("Stopped listening", Ink.MUTED)
        }
        // Built once and kept. Destroying a recognizer starts an asynchronous
        // unbind of the system service, and a session started before that lands
        // is refused with ERROR_SERVER_DISCONNECTED, so every tap after the
        // first used to fail.
        val r = speech ?: SpeechRecognizer.createOnDeviceSpeechRecognizer(this).also {
            speech = it
            it.setRecognitionListener(listener())
        }
        listening = true
        r.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        })
    }

    private fun listener() = object : RecognitionListener {
        override fun onReadyForSpeech(p: Bundle?) = say("Listening...", Ink.LIVE)
        override fun onEndOfSpeech() = say("...", Ink.MUTED)
        override fun onResults(b: Bundle) {
            listening = false
            val said = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (said.isNullOrBlank()) say("Didn't hear anything", Ink.MUTED) else obey(said)
        }
        override fun onError(code: Int) {
            listening = false
            if (cancelling) {
                cancelling = false
                return
            }
            say(
                when (code) {
                    SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that"
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't hear anything"
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE,
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ->
                        "This phone has not downloaded an offline voice model yet. " +
                            "Settings, System, Languages, Speech recognition."
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        "Voice needs microphone permission."
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                    SpeechRecognizer.ERROR_SERVER_DISCONNECTED ->
                        "The phone's voice service dropped. Tap the microphone again."
                    else -> "Voice failed ($code)"
                },
                Ink.MUTED
            )
        }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(v: Float) {}
        override fun onBufferReceived(b: ByteArray?) {}
        override fun onPartialResults(b: Bundle?) {}
        override fun onEvent(a: Int, b: Bundle?) {}
    }

    override fun onRequestPermissionsResult(
        code: Int, perms: Array<out String>, granted: IntArray
    ) {
        super.onRequestPermissionsResult(code, perms, granted)
        if (code == 7 && granted.firstOrNull() == PackageManager.PERMISSION_GRANTED) listen()
    }

    override fun onDestroy() {
        speech?.destroy()
        speech = null
        super.onDestroy()
    }

    /** Types into whatever box is open on the TV: the one thing a d-pad is worst at. */
    private fun keyboardDialog() {
        val box = EditText(this).apply {
            hint = "Type here, send to the TV"
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(dp(22), dp(16), dp(22), dp(16))
        }
        AlertDialog.Builder(this)
            .setTitle("Type on the TV")
            .setMessage("Open a search box on the TV first, then send.")
            .setView(box)
            .setPositiveButton("Send") { _, _ ->
                val t = box.text.toString()
                if (t.isNotEmpty()) bg { it.type(t) }
            }
            .setNeutralButton("Backspace") { _, _ -> bg { it.key("BACKSPACE") } }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun dot(color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    /** A flat key: quiet by design, so the ring stays the thing you look at. */
    private fun key(label: String, keyName: String) = pill(label) { bg { it.key(keyName) } }

    private fun pill(label: String, brand: Int? = null, on: Boolean = false, tap: () -> Unit) =
        TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(
                when {
                    brand != null -> mix(brand, Color.WHITE, 0.52f)
                    on -> Ink.LIVE
                    else -> Ink.TEXT
                }
            )
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = GradientDrawable().apply {
                cornerRadius = dp(22).toFloat()
                setColor(
                    when {
                        brand != null -> mix(brand, Ink.VOID, 0.22f)
                        on -> mix(Ink.LIVE, Ink.VOID, 0.16f)
                        else -> Ink.SLATE
                    }
                )
                setStroke(
                    dp(1), when {
                        brand != null -> mix(brand, Ink.VOID, 0.50f)
                        on -> mix(Ink.LIVE, Ink.VOID, 0.42f)
                        else -> Ink.EDGE
                    }
                )
            }
            isClickable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                tap()
            }
        }

    /** A circular key. Power is the only warm thing on the screen. */
    private fun roundIcon(icon: Int, keyName: String): View = ImageView(this).apply {
        setImageResource(icon)
        scaleType = ImageView.ScaleType.CENTER
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(mix(Ink.HOT, Ink.VOID, 0.18f))
            setStroke(dp(1), mix(Ink.HOT, Ink.VOID, 0.46f))
        }
        contentDescription = "Power"
        isClickable = true
        setOnClickListener {
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            bg { it.key(keyName) }
        }
    }

    private fun round(label: String, keyName: String, hot: Boolean = false) =
        TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(if (hot) Ink.HOT else Ink.TEXT)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (hot) mix(Ink.HOT, Ink.VOID, 0.18f) else Ink.SLATE)
                setStroke(dp(1), if (hot) mix(Ink.HOT, Ink.VOID, 0.46f) else Ink.EDGE)
            }
            isClickable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                bg { it.key(keyName) }
            }
        }

    /** Blends [c] over [bg] at [t], so brand colours sit in the dark theme. */
    private fun mix(c: Int, bg: Int, t: Float): Int = Color.rgb(
        (Color.red(bg) + (Color.red(c) - Color.red(bg)) * t).toInt(),
        (Color.green(bg) + (Color.green(c) - Color.green(bg)) * t).toInt(),
        (Color.blue(bg) + (Color.blue(c) - Color.blue(bg)) * t).toInt(),
    )

    private fun row(vararg views: View, gap: Int = 8, weighted: Boolean = true) =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            views.forEachIndexed { i, v ->
                val lp = LinearLayout.LayoutParams(
                    if (weighted) 0 else WRAP_CONTENT, WRAP_CONTENT,
                    if (weighted) 1f else 0f
                )
                if (i > 0) lp.leftMargin = dp(gap)
                addView(v, lp)
            }
        }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(10), dp(22), dp(26))
        }

        title = TextView(this).apply {
            text = "Remote"
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(Ink.TEXT)
            letterSpacing = -0.01f
            // A name on its own looks like a label. The caret and the ripple
            // are what say it opens something.
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = resources.displayMetrics.widthPixels - dp(150)
            compoundDrawablePadding = dp(7)
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_caret, 0)
            setPadding(dp(4), dp(6), dp(4), dp(6))
            background = this@MainActivity.obtainStyledAttributes(
                intArrayOf(android.R.attr.selectableItemBackground)
            ).let { a -> a.getDrawable(0).also { a.recycle() } }
            contentDescription = "Current TV. Tap to switch TVs or add one."
            setOnClickListener { pickerDialog() }
            setOnLongClickListener { setupDialog(); true }
        }
        statusDot = View(this).apply { background = dot(Ink.MUTED) }

        // The header, not the control cluster: voice is always available, and the
        // four discs below are found by feel and should stay the shape they are.
        val mic = ImageView(this).apply {
            setImageResource(R.drawable.ic_mic)
            scaleType = ImageView.ScaleType.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Ink.SLATE)
                setStroke(dp(1), Ink.EDGE)
            }
            contentDescription = "Speak a command"
            isClickable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                listen()
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            // The title wraps its text so the caret sits beside the name
            // rather than way out at the edge; the spacer holds the dot right.
            addView(title, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            addView(View(this@MainActivity), LinearLayout.LayoutParams(0, dp(1), 1f))
            addView(mic, LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                rightMargin = dp(12)
            })
            addView(statusDot, LinearLayout.LayoutParams(dp(9), dp(9)))
            setPadding(dp(4), dp(6), dp(4), dp(18))
        }

        // Ring flanked by rockers: three distinct silhouettes, found by feel.
        val ring = NavRing(this) { k -> bg { it.key(k) } }
        val vol = Rocker(this, "Vol", "VOL_UP", "VOL_DOWN") { k -> bg { it.key(k) } }
        val ch = Rocker(this, "Ch", "CH_UP", "CH_DOWN") { k -> bg { it.key(k) } }

        val centre = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(vol, LinearLayout.LayoutParams(dp(62), dp(196)))
            addView(ring, LinearLayout.LayoutParams(0, dp(252), 1f).apply {
                leftMargin = dp(14); rightMargin = dp(14)
            })
            addView(ch, LinearLayout.LayoutParams(dp(62), dp(196)))
        }

        note = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Ink.MUTED)
            gravity = Gravity.CENTER
        }

        inputRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Hidden on a VIZIO, whose API offers neither of these.
        rokuRow = row(
            pill("Search") { bg { it.key("SEARCH") } },
            pill("Keyboard") { keyboardDialog() },
            gap = 8,
        )

        // Two bodies under one header: the remote as it was, and the panel.
        // Nothing is shared but the footer, which reports for both.
        remoteBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        panelBody = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        tabs = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun gap(h: Int) = View(this).also {
            remoteBody.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, dp(h)))
        }

        root.addView(header)
        root.addView(tabs)
        root.addView(remoteBody)
        root.addView(panelBody)
        // Fixed-size circles, centred: four stretched ovals read as filler,
        // four deliberate discs read as a control cluster.
        val keyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
            listOf(
                roundIcon(R.drawable.ic_power, "POW_TOGGLE"),
                round("Home", "HOME"),
                round("Input", "INPUT_NEXT"),
                round("Mute", "MUTE_TOGGLE"),
            ).forEachIndexed { i, v ->
                addView(v, LinearLayout.LayoutParams(dp(74), dp(74)).apply {
                    if (i > 0) leftMargin = dp(16)
                })
            }
        }
        remoteBody.addView(keyRow)
        gap(20)
        remoteBody.addView(centre)
        gap(24)
        remoteBody.addView(row(
            key("Back", "BACK"), key("Menu", "MENU"),
            key("Exit", "EXIT"), key("Info", "INFO"), key("CC", "CC_TOGGLE"),
            gap = 6,
        ))
        gap(10)
        remoteBody.addView(row(
            key("◀◀", "SEEK_BACK"), key("▶", "PLAY"),
            key("❙❙", "PAUSE"), key("▶▶", "SEEK_FWD"),
            gap = 6,
        ))
        gap(10)
        remoteBody.addView(rokuRow)
        gap(22)
        remoteBody.addView(row(*APPS.map { a ->
            pill(a.label, brand = a.brand) { bg { it.launch(a) } }
        }.toTypedArray(), gap = 8))
        gap(14)
        remoteBody.addView(inputRow)
        root.addView(note, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(20)
        })

        root.gravity = Gravity.CENTER_VERTICAL
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Ink.VOID)
            isFillViewport = true
            addView(root, MATCH_PARENT, WRAP_CONTENT)
        }
        setContentView(scroll)

        // Edge-to-edge is mandatory from Android 15, so inset the content ourselves
        // or the header hides under the status bar and the last row under the nav bar.
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            v.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }

        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { if (!goBack()) finish() }
        }

        load()
    }

    private fun LinearLayout.children() = (0 until childCount).map { getChildAt(it) }

    private fun load() {
        val list = saved()
        if (list.isEmpty()) {
            title.text = "Remote"
            say("Find my TV", Ink.TEXT) { setupDialog() }
            statusDot.background = dot(Ink.MUTED)
            rokuRow.visibility = View.GONE
            drawTabs()
            return
        }
        val pick = prefs().getString("current", null)
        val tv = list.firstOrNull { it.ip == pick } ?: list[0]
        current = tv
        remote = tv.remote()
        title.text = tv.label
        rokuRow.visibility = if (tv.brand == "roku") View.VISIBLE else View.GONE
        if (tv.brand != "vizio") showPanel(false) else drawTabs()
        refreshInputs()
    }

    /** Switch between the TVs already set up, or add another. */
    private fun pickerDialog() {
        val list = saved()
        if (list.isEmpty()) return setupDialog()
        val labels = (list.map { it.label } + "Add another TV").toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Which TV?")
            .setItems(labels) { _, i ->
                if (i == list.size) return@setItems setupDialog()
                prefs().edit().putString("current", list[i].ip).apply()
                RemoteWidget.refresh(this)
                load()
            }
            .setNeutralButton("Forget this one") { _, _ -> forgetCurrent() }
            .show()
    }

    private fun forgetCurrent() {
        val gone = current ?: return
        val left = saved().filterNot { it.ip == gone.ip }
        store(left, left.firstOrNull()?.ip)
        remote = null
        current = null
        inputRow.removeAllViews()
        toast("Forgot ${gone.label}")
        load()
    }

    private fun refreshInputs(): Unit = bg { t ->
        val name = runCatching { t.name() }.getOrDefault("Remote")
        val (cur, names) = t.inputs()
        ui.post {
            title.text = name
            // The picker should read "Living Room", not the model number we
            // only knew at setup time.
            current?.takeIf { it.label != name }?.let { c ->
                val renamed = c.copy(label = name)
                store(saved().map { if (it.ip == c.ip) renamed else it }, c.ip)
                current = renamed
            }
            statusDot.background = dot(Ink.LIVE)
            say("", Ink.MUTED)
            inputRow.removeAllViews()
            names.chunked(3).forEachIndexed { i, chunk ->
                val chips = chunk.map { n ->
                    pill(n.label, on = n.label == cur) {
                        bg { d -> d.setInput(n.cname); ui.post { refreshInputs() } }
                    }
                }
                val r = row(*chips.toTypedArray(), gap = 8)
                inputRow.addView(r, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    if (i > 0) topMargin = dp(8)
                })
            }
        }
    }

    // ---- Controls -----------------------------------------------------------
    //
    // VIZIO ships its own UI schema: every node of /menu_native carries a TYPE
    // naming the widget it wants. So this draws the tree instead of a screen per
    // setting, and a firmware update that adds a setting turns up on its own.
    //
    // None of it puts a menu on the TV, which is the whole point: the backlight
    // can come down at night without interrupting what is playing.

    private var panelOn = false

    /** Where in the tree the panel is: path to heading, deepest last. */
    private val panelStack = ArrayList<Pair<String, String>>()

    private data class Row(val parent: String, val s: Setting, val meta: JSONObject?)

    /** The toggle. Hidden on a Roku, which has no settings API to draw. */
    private fun drawTabs() {
        tabs.removeAllViews()
        if (current?.brand != "vizio") return
        tabs.addView(
            row(
                pill("Remote", on = !panelOn) { showPanel(false) },
                pill("Controls", on = panelOn) { showPanel(true) },
                gap = 8,
            ),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                .apply { bottomMargin = dp(16) }
        )
    }

    private fun showPanel(on: Boolean) {
        panelOn = on
        if (!on) panelStack.clear()
        remoteBody.visibility = if (on) View.GONE else View.VISIBLE
        panelBody.visibility = if (on) View.VISIBLE else View.GONE
        drawTabs()
        if (on) loadPanel()
    }

    private fun loadPanel() {
        val path = panelStack.lastOrNull()?.first ?: ""
        panelBody.removeAllViews()
        panelBody.addView(panelHint("Reading the TV..."))
        bg { t ->
            val tv = t as? VizioTv ?: throw IllegalStateException("Only a VIZIO has these.")
            var signal = ""
            val favorites = ArrayList<Row>()
            if (path.isEmpty()) {
                // What is actually on the panel right now. Best effort: not every
                // VIZIO carries this submenu, and it is a garnish either way.
                signal = runCatching {
                    val sig = tv.settings("/picture/progaming_engine")
                        .associate { it.cname to it.value }
                    listOfNotNull(sig["resolution"], sig["frame_rate"]?.let { "$it fps" })
                        .joinToString(" \u00b7 ")
                }.getOrDefault("")
                for ((parent, cnames) in FAVORITES) {
                    val found = runCatching { tv.settings(parent) }.getOrNull() ?: continue
                    for (c in cnames) found.firstOrNull { it.cname == c }?.let {
                        favorites += Row(parent, it, describe(tv, "$parent/$c", it))
                    }
                }
            }
            // ponytail: one static GET per widget, serial on the io thread. A
            // menu is a dozen of them on a LAN; batch only if a level drags.
            val here = tv.settings(path).map { n ->
                Row(path, n, if (n.type in WIDGETS) describe(tv, "$path/${n.cname}", n) else null)
            }
            ui.post { drawPanel(signal, favorites.distinctBy { it.s.cname }, here) }
        }
    }

    /**
     * What the static tree says about a node, plus what it leaves out.
     *
     * The picture mode is a T_LIST_X_V1 and this firmware answers for it
     * without ELEMENTS, which would leave the one setting people actually
     * change as a readout. deviceinfo names the modes, so ask there instead.
     */
    private fun describe(tv: VizioTv, path: String, s: Setting): JSONObject? {
        val m = tv.meta(path)
        if (s.cname != "picture_mode" || m?.optJSONArray("ELEMENTS") != null) return m
        val modes = runCatching { tv.pictureModes() }.getOrNull().orEmpty()
        return if (modes.isEmpty()) m else (m ?: JSONObject()).put("ELEMENTS", JSONArray(modes))
    }

    private fun drawPanel(signal: String, favorites: List<Row>, here: List<Row>) {
        panelBody.removeAllViews()
        fun add(v: View, top: Int = 8) = panelBody.addView(
            v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                .apply { topMargin = dp(top) }
        )
        if (panelStack.isEmpty()) {
            if (signal.isNotEmpty()) add(panelHint(signal), 0)
            val lead = if (signal.isEmpty()) 0 else 8
            favorites.forEach { add(widget(it), if (it === favorites.first()) lead else 8) }
            if (here.isNotEmpty()) add(panelHint("All settings"), 22)
        } else {
            add(panelRow("\u2039  " + panelStack.last().second, null) {
                panelStack.removeAt(panelStack.size - 1)
                loadPanel()
            }, 0)
        }
        here.forEach { add(widget(it)) }
        if (favorites.isEmpty() && here.isEmpty()) add(panelHint("Nothing here."), 0)
    }

    /** Draws whatever the TV said this node is. */
    private fun widget(r: Row): View = when {
        r.s.type.startsWith("T_VALUE") -> sliderRow(r)
        r.s.type == "T_MENU_V1" -> panelRow(r.s.label, "\u203a") {
            panelStack.add("${r.parent}/${r.s.cname}" to r.s.label)
            loadPanel()
        }
        // The input list is the remote tab's job, and it reads back as a blob.
        r.s.type.startsWith("T_LIST") && !r.s.type.contains("CURRENT_INPUTS") -> listRow(r)
        // Everything else is a readout. Actions stay untappable on purpose:
        // the ones in here are resets, and none of them want a stray thumb.
        // Some nodes answer with a whole object, and some answer with their own
        // type name. Neither is worth putting in front of anyone.
        else -> panelRow(
            r.s.label,
            r.s.value?.takeIf { r.s.type != "T_PASSWORD_V1" && it != r.s.type }?.take(40),
            null,
        )
    }

    private fun sliderRow(r: Row): View {
        val lo = r.meta?.optInt("MINIMUM", 0) ?: 0
        val hi = r.meta?.optInt("MAXIMUM", 100) ?: 100
        val now = (r.s.value?.toIntOrNull() ?: lo).coerceIn(lo, hi)
        val reading = TextView(this).apply {
            text = "$now"
            typeface = medium()
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Ink.LIVE)
        }
        val bar = SeekBar(this).apply {
            min = lo
            max = hi
            progress = now
            progressTintList = ColorStateList.valueOf(Ink.LIVE)
            thumbTintList = ColorStateList.valueOf(Ink.LIVE)
            progressBackgroundTintList = ColorStateList.valueOf(Ink.EDGE)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(b: SeekBar, p: Int, fromUser: Boolean) {
                    reading.text = "$p"
                }
                override fun onStartTrackingTouch(b: SeekBar) {}
                // On release only. A drag is dozens of values and the TV would
                // answer every one of them.
                override fun onStopTrackingTouch(b: SeekBar) {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    write(r, b.progress, refresh = false)
                }
            })
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = panelFace()
            setPadding(dp(16), dp(12), dp(16), dp(6))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(label(r.s.label), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(reading)
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun listRow(r: Row): View {
        val choices = r.meta?.optJSONArray("ELEMENTS")?.let { a ->
            (0 until a.length()).map { a.optString(it) }
        }.orEmpty()
        // A list the TV would not describe is still worth showing. It just
        // becomes a readout rather than a picker.
        return panelRow(r.s.label, r.s.value, if (choices.isEmpty()) null else ({
            AlertDialog.Builder(this)
                .setTitle(r.s.label)
                .setItems(choices.toTypedArray()) { _, i -> write(r, choices[i], refresh = true) }
                .setNegativeButton("Cancel", null)
                .show()
            Unit
        }))
    }

    /**
     * Sends one settings change.
     *
     * The HASHVAL drawn with goes stale the moment anything writes, this app
     * included, so the node is read again first rather than trusted.
     */
    private fun write(r: Row, value: Any, refresh: Boolean) = bg { t ->
        val tv = t as VizioTv
        val path = "${r.parent}/${r.s.cname}"
        val fresh = tv.settings(r.parent).firstOrNull { it.cname == r.s.cname }
            ?: throw IllegalStateException("${r.s.label} is gone from the TV")
        tv.put(path, fresh.hash, value)
        ui.post {
            say("${r.s.label}: $value", Ink.LIVE)
            if (refresh && panelOn) loadPanel()
        }
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        typeface = medium()
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setTextColor(Ink.TEXT)
    }

    private fun panelFace() = GradientDrawable().apply {
        cornerRadius = dp(16).toFloat()
        setColor(Ink.SLATE)
        setStroke(dp(1), Ink.EDGE)
    }

    private fun panelHint(text: String) = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTextColor(Ink.MUTED)
        setPadding(dp(6), dp(2), dp(6), dp(6))
    }

    /** A label, what the TV currently says, and sometimes a way to change it. */
    private fun panelRow(name: String, value: String?, tap: (() -> Unit)?) =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = panelFace()
            setPadding(dp(16), dp(15), dp(16), dp(15))
            addView(label(name), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            if (value != null) addView(TextView(this@MainActivity).apply {
                text = value
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(if (tap != null) Ink.LIVE else Ink.MUTED)
            })
            if (tap != null) {
                isClickable = true
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    tap()
                }
            }
        }

    /** True when back belonged to the panel. */
    private fun goBack(): Boolean {
        if (!panelOn) return false
        if (panelStack.isEmpty()) showPanel(false)
        else {
            panelStack.removeAt(panelStack.size - 1)
            loadPanel()
        }
        return true
    }

    @Deprecated("Android 15 routes back through OnBackInvokedDispatcher instead.")
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (!goBack()) super.onBackPressed()
    }

    private fun setupDialog() {
        val ipBox = EditText(this).apply {
            hint = "Searching your Wi-Fi..."
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Add a TV")
            .setMessage("The TV and this phone must be on the same Wi-Fi.")
            .setView(ipBox)
            .setPositiveButton("Add", null)   // set below, so it can validate first
            .setNegativeButton("Cancel", null)
            .create()
        dlg.show()

        // Always scan: a saved address goes stale the moment DHCP moves the TV,
        // so re-offering the address we actually found beats trusting the old one.
        io.execute {
            val known = saved().map { it.ip }
            val found = Discovery.scan().filterNot { it.ip in known }
            Log.i("VizRemote", "discovery found $found")
            ui.post {
                if (!dlg.isShowing) return@post
                when {
                    found.isEmpty() -> {
                        ipBox.hint = "No TV found - type its IP"
                        if (ipBox.text.isEmpty())
                            dlg.setMessage("No new TV found. Check Wi-Fi, or type the IP.")
                    }
                    found.size == 1 -> {
                        ipBox.setText(found[0].ip)
                        dlg.setMessage("Found ${found[0].model} at ${found[0].ip}.")
                    }
                    else -> {
                        dlg.dismiss()
                        chooseFound(found)
                    }
                }
            }
        }

        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val ip = ipBox.text.toString().trim()
            if (ip.isEmpty()) {
                toast("Still looking - or type the TV's IP")
                return@setOnClickListener
            }
            dlg.dismiss()
            io.execute {
                try {
                    addTv(Discovery.probe(ip))
                } catch (e: Exception) {
                    Log.e("VizRemote", "probe failed", e)
                    ui.post { fail("Nothing answered at $ip") }
                }
            }
        }
    }

    private fun chooseFound(found: List<Found>) {
        AlertDialog.Builder(this)
            .setTitle("Which TV?")
            .setItems(found.map { "${it.model} (${it.ip})" }.toTypedArray()) { _, i ->
                io.execute { addTv(found[i]) }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** A Roku needs only its address. A VIZIO needs a PIN off its screen. */
    private fun addTv(f: Found) {
        if (f.brand == "roku") {
            keep(Saved("roku", f.ip, f.model, null))
            ui.post { toast("Added ${f.model}"); load() }
            return
        }
        try {
            val req = VizioTv(f.ip, null).pairStart(deviceId(), Build.MODEL ?: "Android")
            ui.post { pinDialog(f, req) }
        } catch (e: Exception) {
            Log.e("VizRemote", "pairStart failed", e)
            ui.post { fail("Can't reach ${f.ip}: ${e.message}") }
        }
    }

    /** Adds [tv], replacing any earlier entry at the same address, and selects it. */
    private fun keep(tv: Saved) {
        store(saved().filterNot { it.ip == tv.ip } + tv, tv.ip)
    }

    private fun pinDialog(f: Found, reqToken: Long) {
        val pinBox = EditText(this).apply {
            hint = "PIN on screen"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        AlertDialog.Builder(this)
            .setTitle("Enter PIN")
            .setView(pinBox)
            .setPositiveButton("Pair") { _, _ ->
                val pin = pinBox.text.toString().trim()
                io.execute {
                    try {
                        val auth = VizioTv(f.ip, null).pairFinish(pin, reqToken, deviceId())
                        keep(Saved("vizio", f.ip, f.model, auth))
                        ui.post { toast("Paired"); load() }
                    } catch (e: Exception) {
                        Log.e("VizRemote", "pairFinish failed", e)
                        ui.post { fail("Pairing failed: ${e.message}") }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
