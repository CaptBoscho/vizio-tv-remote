package com.corbin.vizremote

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
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.os.Handler
import android.os.Looper
import android.text.InputType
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
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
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

/**
 * A launchable SmartCast app.
 *
 * [payloads] is tried in order. Prime Video genuinely differs by chipset
 * (NAME_SPACE 2/APP_ID 4 on most sets, 3/3 on several MediaTek ones) and the
 * TV reports CHIPSET as a bare integer that does not map to the keys VIZIO's
 * own availability file uses. Trying the candidates is cheaper and more
 * portable than a lookup table nobody can complete.
 */
data class AppDef(val label: String, val brand: Int, val payloads: List<Pair<Int, String>>)

/** Source: VIZIO's app_availability_prod.json and the Vizio_SmartCast_API reference. */
val APPS = listOf(
    AppDef("Netflix", 0xFFE50914.toInt(), listOf(3 to "1")),
    AppDef("Prime Video", 0xFF00A8E1.toInt(), listOf(2 to "4", 3 to "3")),
    AppDef("Disney+", 0xFF0063E5.toInt(), listOf(2 to "75")),
)

/** A SmartCast device answering on the control port. */
data class Found(val ip: String, val model: String)

/**
 * Finds SmartCast devices by probing the local /24 on the control port.
 *
 * ponytail: a flat /24 sweep rather than SSDP. SSDP means multicast, which
 * plenty of home routers and Android's own power saving drop, so the dumb
 * version is the one that actually works. Home subnets wider than /24 would
 * need a real discovery protocol.
 */
object Discovery {
    const val PORT = 7345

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
                try {
                    Socket().use { sock ->
                        sock.connect(InetSocketAddress(ip, PORT), timeoutMs)
                    }
                    // Port alone proves nothing; only a real device info reply does.
                    val info = Tv(ip, null)
                        .call("/state/device/deviceinfo", null, "GET")
                        .getJSONArray("ITEMS").getJSONObject(0)
                        .getJSONObject("VALUE")
                    hits += Found(ip, info.optString("MODEL_NAME", "VIZIO"))
                } catch (_: Exception) {
                    // not a TV, or nothing there at all
                }
            }
        }
        pool.shutdown()
        pool.awaitTermination(25, TimeUnit.SECONDS)
        return hits.sortedBy { it.ip }
    }
}

/** The TV reads back a user label ("HDMI-1") but only accepts [cname] ("hdmi1") when set. */
data class Input(val cname: String, val label: String)

class Tv(private val ip: String, private val token: String?) {

    fun call(path: String, body: String?, method: String): JSONObject {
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

    fun key(name: String) {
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

    fun inputs(): Pair<String, List<Input>> {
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

    fun launch(app: AppDef) {
        var last = "no response"
        for ((ns, id) in app.payloads) {
            val r = call(
                "/app/launch",
                """{"VALUE":{"MESSAGE":null,"NAME_SPACE":$ns,"APP_ID":"$id"}}""", "PUT"
            )
            val res = r.optJSONObject("STATUS")?.optString("RESULT") ?: ""
            if (res.equals("SUCCESS", true)) return
            last = res.ifEmpty { "no status" }
        }
        throw IllegalStateException("${app.label}: $last")
    }

    fun setInput(cname: String) {
        val (_, hash) = currentInput()
        val r = call(
            "/menu_native/dynamic/tv_settings/devices/current_input",
            """{"REQUEST":"MODIFY","HASHVAL":$hash,"VALUE":"$cname"}""", "PUT"
        )
        val result = r.getJSONObject("STATUS").getString("RESULT")
        require(result == "SUCCESS") { "input $cname: $result" }
    }

    /** The TV's own friendly name, e.g. "Living Room". */
    fun name(): String = call("/state/device/deviceinfo", null, "GET")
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
                lit = key
                glow = 1f
                anim?.cancel()
                invalidate()
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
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
                if (e.actionMasked == MotionEvent.ACTION_UP) performClick()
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
    private var tv: Tv? = null

    private fun prefs() = getSharedPreferences("viz", Context.MODE_PRIVATE)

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
    private fun bg(work: (Tv) -> Unit) {
        val t = tv ?: return toast("Not set up yet")
        io.execute {
            try {
                work(t)
            } catch (e: Exception) {
                Log.e("VizRemote", "request failed", e)
                ui.post { fail(e.message ?: "That did not reach the TV") }
            }
        }
    }

    private fun fail(m: String) {
        // Anything that mentions pairing is recoverable by pairing, so make the
        // message itself the button rather than pointing at a heading whose text
        // changes once the TV is known.
        val canPair = m.contains("paired", ignoreCase = true)
        say(m, Ink.HOT, action = canPair)
        statusDot.background = dot(Ink.HOT)
    }

    /** The footer: a sentence, and when [action] is set, a thing you can press. */
    private fun say(text: String, color: Int, action: Boolean) {
        note.text = text
        note.setTextColor(color)
        note.isClickable = action
        note.background = if (action) GradientDrawable().apply {
            cornerRadius = dp(22).toFloat()
            setColor(Ink.SLATE)
            setStroke(dp(1), Ink.EDGE)
        } else null
        note.setPadding(dp(18), dp(12), dp(18), dp(12))
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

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
            setOnLongClickListener { setupDialog(); true }
        }
        statusDot = View(this).apply { background = dot(Ink.MUTED) }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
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
            setOnClickListener { setupDialog() }
        }

        inputRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        fun gap(h: Int) = View(this).also {
            root.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, dp(h)))
        }

        root.addView(header)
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
        root.addView(keyRow)
        gap(20)
        root.addView(centre)
        gap(24)
        root.addView(row(
            key("Back", "BACK"), key("Menu", "MENU"),
            key("Exit", "EXIT"), key("Info", "INFO"), key("CC", "CC_TOGGLE"),
            gap = 6,
        ))
        gap(10)
        root.addView(row(
            key("◀◀", "SEEK_BACK"), key("▶", "PLAY"),
            key("❙❙", "PAUSE"), key("▶▶", "SEEK_FWD"),
            gap = 6,
        ))
        gap(22)
        root.addView(row(*APPS.map { a ->
            pill(a.label, brand = a.brand) { bg { it.launch(a) } }
        }.toTypedArray(), gap = 8))
        gap(14)
        root.addView(inputRow)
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

        load()
    }

    private fun LinearLayout.children() = (0 until childCount).map { getChildAt(it) }

    private fun load() {
        val ip = prefs().getString("ip", null)
        val token = prefs().getString("token", null)
        if (ip == null || token == null) {
            say("Find my TV", Ink.TEXT, action = true)
            statusDot.background = dot(Ink.MUTED)
            return
        }
        tv = Tv(ip, token)
        refreshInputs()
    }

    private fun refreshInputs(): Unit = bg { t ->
        val name = runCatching { t.name() }.getOrDefault("Remote")
        val (cur, names) = t.inputs()
        ui.post {
            title.text = name
            statusDot.background = dot(Ink.LIVE)
            say("", Ink.MUTED, action = false)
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

    private fun setupDialog() {
        val ipBox = EditText(this).apply {
            hint = "Searching for your TV..."
            inputType = InputType.TYPE_CLASS_TEXT
            setText(prefs().getString("ip", ""))
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Pair with TV")
            .setMessage("Both the TV and this phone must be on the same Wi-Fi. The TV will show a 4-digit PIN.")
            .setView(ipBox)
            .setPositiveButton("Start", null)   // set below, so it can validate first
            .setNegativeButton("Cancel", null)
            .create()
        dlg.show()

        // Always scan: a saved address goes stale the moment DHCP moves the TV,
        // so re-offering the address we actually found beats trusting the old one.
        io.execute {
            val found = Discovery.scan()
            Log.i("VizRemote", "discovery found $found")
            ui.post {
                if (!dlg.isShowing) return@post
                if (found.isEmpty()) {
                    ipBox.hint = "No TV found - type its IP"
                    if (ipBox.text.isEmpty()) dlg.setMessage("No TV found. Check Wi-Fi, or type the IP.")
                } else {
                    ipBox.setText(found[0].ip)
                    dlg.setMessage("Found ${found[0].model} at ${found[0].ip}. The TV will show a 4-digit PIN.")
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
                    val req = Tv(ip, null).pairStart(deviceId(), Build.MODEL ?: "Android")
                    ui.post { pinDialog(ip, req) }
                } catch (e: Exception) {
                    Log.e("VizRemote", "pairStart failed", e)
                    ui.post { fail("Can't reach $ip: ${e.message}") }
                }
            }
        }
    }

    private fun pinDialog(ip: String, reqToken: Long) {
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
                        val auth = Tv(ip, null).pairFinish(pin, reqToken, deviceId())
                        prefs().edit().putString("ip", ip).putString("token", auth).apply()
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
