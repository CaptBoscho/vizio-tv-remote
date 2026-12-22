package com.corbin.vizremote

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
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
import android.widget.GridLayout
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
            JSONObject(s)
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

    fun pairStart(): Long = call(
        "/pairing/start", """{"DEVICE_ID":"vizremote","DEVICE_NAME":"Android"}""", "PUT"
    ).getJSONObject("ITEM").getLong("PAIRING_REQ_TOKEN")

    fun pairFinish(pin: String, reqToken: Long): String = call(
        "/pairing/pair",
        """{"DEVICE_ID":"vizremote","CHALLENGE_TYPE":1,"RESPONSE_VALUE":"$pin","PAIRING_REQ_TOKEN":$reqToken}""",
        "PUT"
    ).getJSONObject("ITEM").getString("AUTH_TOKEN")
}

class MainActivity : Activity() {

    private val io = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var inputRow: GridLayout
    private var tv: Tv? = null

    private fun prefs() = getSharedPreferences("viz", Context.MODE_PRIVATE)
    private fun dp(v: Int) = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    /** Runs [work] off the main thread; reports failures instead of swallowing them. */
    private fun bg(work: (Tv) -> Unit) {
        val t = tv ?: return toast("Not set up yet - long-press the title")
        io.execute {
            try {
                work(t)
            } catch (e: Exception) {
                Log.e("VizRemote", "request failed", e)
                ui.post { fail(e.message ?: "failed") }
            }
        }
    }

    private fun fail(m: String) {
        status.text = m
        status.setTextColor(0xFFFF8D98.toInt())
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    /** Blends [c] over [bg] at [t], so brand colours sit in the dark theme. */
    private fun mix(c: Int, bg: Int, t: Float): Int = Color.rgb(
        (Color.red(bg) + (Color.red(c) - Color.red(bg)) * t).toInt(),
        (Color.green(bg) + (Color.green(c) - Color.green(bg)) * t).toInt(),
        (Color.blue(bg) + (Color.blue(c) - Color.blue(bg)) * t).toInt(),
    )

    private fun btn(
        label: String, accent: Int = 0, brand: Int? = null, onTap: (View) -> Unit
    ): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            val base = 0xFF101014.toInt()
            setTextColor(
                when {
                    brand != null -> mix(brand, Color.WHITE, 0.55f)
                    accent == 2 -> 0xFFFF8D98.toInt()
                    else -> Color.WHITE
                }
            )
            background = GradientDrawable().apply {
                cornerRadius = dp(13).toFloat()
                setColor(
                    when {
                        brand != null -> mix(brand, base, 0.20f)
                        accent == 2 -> 0xFF3A1418.toInt()
                        accent == 1 -> 0xFF27272F.toInt()
                        else -> 0xFF1C1C22.toInt()
                    }
                )
                setStroke(
                    dp(1), when {
                        brand != null -> mix(brand, base, 0.48f)
                        accent == 2 -> 0xFF5E1F26.toInt()
                        else -> 0xFF2C2C33.toInt()
                    }
                )
            }
            setPadding(0, dp(16), 0, dp(16))
            stateListAnimator = null
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onTap(it)
            }
        }

    private fun grid(cols: Int, vararg cells: View?) = GridLayout(this).apply {
        columnCount = cols
        cells.forEach { v ->
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                height = WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(dp(4), dp(4), dp(4), dp(4))
            }
            addView(v ?: View(this@MainActivity), lp)
        }
    }

    private fun heading(t: String) = TextView(this).apply {
        text = t.uppercase()
        setTextColor(0xFF71717D.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        letterSpacing = 0.09f
        setPadding(dp(6), dp(18), 0, dp(4))
    }

    private fun keyBtn(label: String, key: String, accent: Int = 0) =
        btn(label, accent) { bg { it.key(key) } }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.statusBarColor = 0xFF101014.toInt()
        window.navigationBarColor = 0xFF101014.toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF101014.toInt())
            setPadding(dp(10), dp(14), dp(10), dp(28))
        }

        val title = TextView(this).apply {
            text = "TV Remote"
            setTextColor(0xFFE8E8EA.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(6), 0, 0, dp(10))
            setOnLongClickListener { setupDialog(); true }
        }

        status = TextView(this).apply {
            setTextColor(0xFF71717D.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        }

        inputRow = grid(3)

        root.addView(title)
        root.addView(grid(3,
            keyBtn("Power", "POW_TOGGLE", 2),
            keyBtn("Input", "INPUT_NEXT"),
            keyBtn("Home", "HOME")))
        root.addView(heading("Navigate"))
        root.addView(grid(3,
            null, keyBtn("▲", "UP"), null,
            keyBtn("◀", "LEFT"), keyBtn("OK", "OK", 1), keyBtn("▶", "RIGHT"),
            null, keyBtn("▼", "DOWN"), null))
        root.addView(grid(4,
            keyBtn("Back", "BACK"), keyBtn("Menu", "MENU"),
            keyBtn("Exit", "EXIT"), keyBtn("Info", "INFO")))
        root.addView(heading("Volume & Channel"))
        root.addView(grid(3,
            keyBtn("Vol +", "VOL_UP"), keyBtn("Mute", "MUTE_TOGGLE"), keyBtn("Ch +", "CH_UP"),
            keyBtn("Vol −", "VOL_DOWN"), keyBtn("CC", "CC_TOGGLE"), keyBtn("Ch −", "CH_DOWN")))
        root.addView(heading("Playback"))
        root.addView(grid(4,
            keyBtn("◀◀", "SEEK_BACK"), keyBtn("▶", "PLAY"),
            keyBtn("❙❙", "PAUSE"), keyBtn("▶▶", "SEEK_FWD")))
        root.addView(heading("Apps"))
        root.addView(grid(3, *APPS.map { a ->
            btn(a.label, brand = a.brand) { bg { it.launch(a) } }
        }.toTypedArray()))
        root.addView(heading("Inputs"))
        root.addView(inputRow)
        root.addView(status)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(0xFF101014.toInt())
            addView(root, MATCH_PARENT, WRAP_CONTENT)
        }
        setContentView(scroll)

        // Edge-to-edge is mandatory from Android 15, so inset the content ourselves
        // or the title hides under the status bar and the last row under the nav bar.
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            v.setPadding(0, bars.top, 0, bars.bottom)
            insets
        }

        load()
    }

    private fun load() {
        val ip = prefs().getString("ip", null)
        val token = prefs().getString("token", null)
        if (ip == null || token == null) {
            status.text = "Long-press the title to set up"
            return
        }
        tv = Tv(ip, token)
        refreshInputs()
    }

    private fun refreshInputs(): Unit = bg { t ->
        val (cur, names) = t.inputs()
        ui.post {
            inputRow.removeAllViews()
            names.forEach { n ->
                val b = btn(n.label, if (n.label == cur) 1 else 0) {
                    bg { d -> d.setInput(n.cname); ui.post { refreshInputs() } }
                }
                inputRow.addView(b, GridLayout.LayoutParams().apply {
                    width = 0
                    height = WRAP_CONTENT
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                })
            }
            status.text = "Connected · $cur"
            status.setTextColor(0xFF6EE7A0.toInt())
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
                    val req = Tv(ip, null).pairStart()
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
                        val auth = Tv(ip, null).pairFinish(pin, reqToken)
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
