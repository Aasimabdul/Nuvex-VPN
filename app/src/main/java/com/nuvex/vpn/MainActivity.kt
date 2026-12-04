package com.nuvex.vpn

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.UnknownHostException
import com.wireguard.android.backend.Tunnel

private object P {
    val bg = Color.rgb(5, 8, 20); val panel = Color.rgb(15, 20, 38)
    val raised = Color.rgb(31, 25, 57); val blue = Color.rgb(153, 67, 255)
    val cyan = Color.rgb(196, 111, 255); val text = Color.rgb(245, 244, 255)
    val muted = Color.rgb(164, 166, 194); val stroke = Color.rgb(51, 43, 79)
    val green = Color.rgb(54, 239, 157); val red = Color.rgb(255, 76, 101); val amber = Color.rgb(255, 193, 77)
}
private data class Profile(val flag: String, val name: String, val server: String, val config: String, val endpoint: String = "")

/** Country configs bundled in app/src/main/assets/configs/ (git-ignored, they contain private keys). */
private data class BundledServer(val file: String, val code: String, val country: String, val flag: String)
private val BUNDLED_SERVERS = listOf(
    BundledServer("us.conf", "US", "United States", "🇺🇸"),
    BundledServer("ca.conf", "CA", "Canada", "🇨🇦"),
    BundledServer("nl.conf", "NL", "Netherlands", "🇳🇱"),
    BundledServer("sg.conf", "SG", "Singapore", "🇸🇬"),
    BundledServer("ro.conf", "RO", "Romania", "🇷🇴")
)

class MainActivity : Activity() {
    private val profiles = mutableListOf<Profile>()
    private var selected = 0
    /** True only after the tunnel is up AND a WireGuard handshake with the server was observed. */
    private var connected = false
    @Volatile private var busy = false
    @Volatile private var verifying = false
    private var networkLost = false
    private val underlying = HashSet<Network>()
    private val engine by lazy { WireGuardEngine.shared(this) }
    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { runOnUiThread { onNetworkAvailable(network) } }
        override fun onLost(network: Network) { runOnUiThread { onNetworkLost(network) } }
    }
    private lateinit var list: LinearLayout
    private lateinit var status: TextView
    private lateinit var detail: TextView
    private lateinit var connect: TextView
    private lateinit var count: TextView
    private lateinit var selectedText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = P.bg
        window.navigationBarColor = P.bg
        window.decorView.systemUiVisibility = 0
        val scroll = ScrollView(this).apply { setBackgroundColor(P.bg); isFillViewport = true; clipToPadding = false; overScrollMode = View.OVER_SCROLL_NEVER }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(14), dp(20), dp(26)) }
        scroll.addView(root); setContentView(scroll)
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(label("⬡  Nuvex VPN", 25f, P.text, true), LinearLayout.LayoutParams(0, dp(48), 1f))
        header.addView(pill("✦ FREE", P.raised, P.cyan)); root.addView(header)
        root.addView(label("WireGuard tunnel  ·  your servers", 13f, P.muted), margin(0, 18))
        root.addView(label("YOUR CONNECTION", 12f, P.cyan, true).apply { gravity = Gravity.CENTER }, margin(8, 4))
        root.addView(label("One tap to feel safer.", 22f, P.text, true).apply { gravity = Gravity.CENTER }, margin(0, 5))
        root.addView(label("Choose your location below.", 14f, P.muted).apply { gravity = Gravity.CENTER }, margin(0, 14))
        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(12), dp(16), dp(12), dp(16)); background = rounded(P.panel, 22, P.stroke) }
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.gravity = Gravity.CENTER
        top.addView(TextView(this).apply { text = "⛨"; textSize = 25f; gravity = Gravity.CENTER; setTextColor(P.cyan); background = rounded(P.raised, 18, P.stroke) }, LinearLayout.LayoutParams(dp(54), dp(54)).apply { rightMargin = dp(12) })
        val statusCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        status = label("NOT CONNECTED", 17f, P.text, true).apply { gravity = Gravity.CENTER }
        detail = label("Pick a country, then tap Connect.", 13f, P.muted).apply { gravity = Gravity.CENTER }
        statusCol.addView(status); statusCol.addView(detail, margin(5, 0))
        top.addView(statusCol, LinearLayout.LayoutParams(0, -2, 1f)); card.addView(top, margin(0, 10))
        connect = button("⏻\nCONNECT", P.blue).apply {
            textSize = 19f; minHeight = dp(0); gravity = Gravity.CENTER
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(Color.rgb(191, 104, 255), Color.rgb(100, 39, 230))).apply { shape = GradientDrawable.OVAL; setStroke(dp(4), Color.rgb(74, 37, 119)) }
        }
        connect.setOnClickListener {
            if (connected || (!busy && !verifying && engine.currentState() == Tunnel.State.UP)) disconnectVpn()
            else if (profiles.isEmpty()) showStatus("NO SERVERS", "No server configs are bundled in this build.")
            else {
                val intent = VpnService.prepare(this)
                if (intent != null) {
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, VPN_PERMISSION)
                } else connectVpn()
            }
        }
        val connectHolder = LinearLayout(this).apply { gravity = Gravity.CENTER; orientation = LinearLayout.VERTICAL }
        connectHolder.addView(connect, LinearLayout.LayoutParams(dp(220), dp(220)))
        card.addView(connectHolder, margin(14, 8)); root.addView(card, margin(0, 14))
        val section = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        section.addView(label("SERVER LOCATIONS", 15f, P.text, true), LinearLayout.LayoutParams(0, dp(30), 1f))
        count = label("0 LOCATIONS", 12f, P.muted, true); section.addView(count); root.addView(section, margin(0, 6))
        selectedText = label("Select a location", 13f, P.cyan, true); root.addView(selectedText, margin(0, 8))
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }; root.addView(list)
        val importButton = button("＋  Import WireGuard .conf files", P.raised).apply {
            setTextColor(P.cyan); minHeight = dp(54)
            setOnClickListener { pickConfigs() }
        }
        root.addView(importButton, margin(10, 0))
        root.addView(label("Config files stay on this device; never upload private keys publicly.", 12f, P.muted), margin(8, 0))
        val killSwitch = button("Kill switch: Android VPN settings", P.raised).apply {
            setTextColor(P.cyan); textSize = 13f; minHeight = dp(48)
            setOnClickListener {
                try { startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) }
                catch (e: android.content.ActivityNotFoundException) { Toast.makeText(this@MainActivity, "VPN settings are not available on this device.", Toast.LENGTH_LONG).show() }
            }
        }
        root.addView(killSwitch, margin(10, 0))
        root.addView(label("For leak protection, enable Always-on VPN and Block connections without VPN there (if listed for Nuvex).", 12f, P.muted), margin(6, 0))
        root.addView(label("DARK NAVY  ·  NEON CYAN  ·  WIREGUARD", 9f, P.muted).apply { gravity = Gravity.CENTER; letterSpacing = 0.035f }, margin(18, 0))
        loadBundledProfiles()
        renderProfiles()
    }

    override fun onStart() {
        super.onStart()
        underlying.clear()
        val cm = getSystemService(ConnectivityManager::class.java)
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        cm.registerNetworkCallback(request, netCallback)
    }

    override fun onStop() {
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(netCallback)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        engine.stateListener = { state -> runOnUiThread { onTunnelStateChanged(state) } }
        syncWithEngine()
    }

    override fun onDestroy() {
        engine.stateListener = null
        super.onDestroy()
    }

    /** Re-reads the real tunnel state (e.g. after the screen was closed and reopened). */
    private fun syncWithEngine() {
        if (busy) return
        val up = engine.currentState() == Tunnel.State.UP
        if (!up) {
            if (connected) { connected = false; showStatus("DISCONNECTED", "VPN tunnel stopped."); connect.text = "⏻\nCONNECT" }
            return
        }
        val label = engine.activeLabel ?: "server"
        connect.text = "⏻\nDISCONNECT"
        if (engine.verified) { connected = true; showStatus("CONNECTED", "Handshake verified · $label") }
        else { connected = false; startVerification(label, engine.startedAtMillis, tearDownOnFailure = false) }
    }

    private fun onTunnelStateChanged(state: Tunnel.State) {
        if (state == Tunnel.State.DOWN && connected && !busy) {
            connected = false; engine.verified = false
            showStatus("DISCONNECTED", "VPN tunnel stopped (revoked by Android or another VPN app).")
            connect.text = "⏻\nCONNECT"; connect.isEnabled = true
        }
    }

    private fun onNetworkAvailable(network: Network) {
        underlying.add(network)
        if (networkLost && connected) {
            networkLost = false
            connected = false; engine.verified = false
            startVerification(engine.activeLabel ?: "server", System.currentTimeMillis(), tearDownOnFailure = false)
        } else networkLost = false
    }

    private fun onNetworkLost(network: Network) {
        underlying.remove(network)
        if (underlying.isEmpty() && connected) {
            networkLost = true
            showStatus("NETWORK LOST", "No internet. The tunnel stays up and keeps blocking traffic until a network returns.")
        }
    }

    /**
     * Waits for a real WireGuard handshake after [since]. Only then is "CONNECTED" shown.
     * A DNS lookup is issued only to make WireGuard send its first packet; its result is ignored
     * because success is judged purely by the handshake.
     */
    private fun startVerification(label: String, since: Long, tearDownOnFailure: Boolean) {
        if (verifying) return
        verifying = true
        showStatus("VERIFYING…", "Waiting for the server handshake · $label")
        connect.isEnabled = false
        Thread {
            val ok = awaitHandshake(since)
            verifying = false
            if (ok) engine.verified = true
            runOnUiThread {
                connected = ok
                if (ok) {
                    showStatus("CONNECTED", "Handshake verified · $label")
                    connect.text = "⏻\nDISCONNECT"; connect.isEnabled = true
                } else if (tearDownOnFailure) {
                    busy = true
                    Thread {
                        val error = runCatching { engine.disconnect() }.exceptionOrNull()
                        runOnUiThread {
                            busy = false
                            connect.text = "⏻\nTRY AGAIN"; connect.isEnabled = true
                            showStatus("CONNECTION FAILED", if (error == null) "No handshake from the server within 20 s. Check the config and that the server is reachable." else "No handshake, and the tunnel could not be stopped cleanly.")
                        }
                    }.start()
                } else {
                    showStatus("NOT VERIFIED", "Tunnel is up but the server did not answer. Traffic is blocked; disconnect or wait.")
                    connect.text = "⏻\nDISCONNECT"; connect.isEnabled = true
                }
            }
        }.start()
    }

    private fun awaitHandshake(since: Long): Boolean {
        Thread {
            try { InetAddress.getByName("one.one.one.one") }
            catch (e: UnknownHostException) { /* expected until the tunnel has a handshake; not used as a success signal */ }
        }.apply { isDaemon = true }.start()
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            val state = runCatching { engine.currentState() }.getOrDefault(Tunnel.State.DOWN)
            if (state != Tunnel.State.UP) return false
            val handshake = runCatching { engine.latestHandshakeEpochMillis() }.getOrDefault(0L)
            if (handshake >= since && handshake > 0L) return true
            Thread.sleep(500)
        }
        return false
    }

    /** Reads the bundled country configs. A missing or invalid file is skipped, never faked. */
    private fun loadBundledProfiles() {
        profiles.clear()
        for (server in BUNDLED_SERVERS) {
            val raw = runCatching { assets.open("configs/" + server.file).bufferedReader().use { it.readText() } }.getOrNull() ?: continue
            if (!raw.contains("[Interface]") || !raw.contains("[Peer]") || !Regex("(?m)^\\s*PrivateKey\\s*=").containsMatchIn(raw)) continue
            val number = Regex("(?m)^\\s*#\\s*" + server.code + "-FREE#([0-9]+)").find(raw)?.groupValues?.get(1)
            profiles.add(Profile(server.flag, server.country, if (number != null) "Free server #" + number else "Free server", raw.trim()))
        }
        selected = 0
    }

    private fun pickConfigs() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/plain", "application/octet-stream"))
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, IMPORT_CONFIG)
    }

    @Deprecated("Uses Activity results for broad Android compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == VPN_PERMISSION) {
            if (resultCode == RESULT_OK) connectVpn()
            else showStatus("VPN PERMISSION DENIED", "Allow Android's VPN prompt to continue.")
            return
        }
        if (requestCode != IMPORT_CONFIG || resultCode != RESULT_OK || data == null) return
        val uris = mutableListOf<android.net.Uri>()
        data.clipData?.let { clip -> for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri) }
        if (uris.isEmpty()) data.data?.let { uris.add(it) }
        var added = 0
        for (uri in uris) {
            val raw = runCatching {
                contentResolver.openInputStream(uri).use { stream ->
                    requireNotNull(stream)
                    BufferedReader(InputStreamReader(stream)).use { it.readText() }
                }
            }.getOrNull() ?: continue
            if (!raw.contains("[Interface]") || !raw.contains("[Peer]") ||
                !Regex("(?m)^\\s*PrivateKey\\s*=").containsMatchIn(raw)) continue
            val endpoint = Regex("(?m)^\\s*Endpoint\\s*=\\s*(.+?)\\s*$").find(raw)?.groupValues?.get(1) ?: continue
            if (profiles.any { it.endpoint == endpoint }) continue
            val tag = Regex("(?m)^\\s*#\\s*([A-Z]{2})-FREE#([0-9]+)").find(raw)
            val code = tag?.groupValues?.get(1) ?: ""
            val num = tag?.groupValues?.get(2) ?: ""
            val country = when (code) { "SG" -> "Singapore"; "RO" -> "Romania"; "NL" -> "Netherlands"; "US" -> "United States"; "CA" -> "Canada"; else -> "Imported server" }
            val flag = when (code) { "SG" -> "🇸🇬"; "RO" -> "🇷🇴"; "NL" -> "🇳🇱"; "US" -> "🇺🇸"; "CA" -> "🇨🇦"; else -> "🌐" }
            profiles.add(Profile(flag, country, if (num.isNotEmpty()) "Free server #$num" else endpoint, raw.trim(), endpoint))
            added++
        }
        selected = 0
        renderProfiles()
        Toast.makeText(this, if (added > 0) "Imported $added server config(s)" else "No valid new .conf files found", Toast.LENGTH_LONG).show()
    }

    private fun connectVpn() {
        val profile = profiles.getOrNull(selected) ?: run { showStatus("CHOOSE A SERVER", "Select a country first."); return }
        showStatus("CONNECTING…", profile.name); connect.isEnabled = false
        busy = true
        Thread {
            try {
                engine.connect("nuvex", profile.config) { state -> runOnUiThread { onTunnelStateChanged(state) } }
                engine.activeLabel = profile.name
                runOnUiThread { busy = false; connect.text = "⏻\nDISCONNECT"; startVerification(profile.name, engine.startedAtMillis, tearDownOnFailure = true) }
            } catch (e: Exception) {
                runOnUiThread {
                    busy = false; connected = false
                    showStatus("CONNECTION FAILED", e.message?.take(100) ?: "Check the config and server.")
                    connect.text = "⏻\nTRY AGAIN"; connect.isEnabled = true
                }
            }
        }.start()
    }

    private fun disconnectVpn() {
        connect.isEnabled = false
        busy = true
        Thread {
            val error = runCatching { engine.disconnect() }.exceptionOrNull()
            val stillUp = runCatching { engine.currentState() == Tunnel.State.UP }.getOrDefault(false)
            runOnUiThread {
                busy = false; networkLost = false
                connected = stillUp
                if (error == null) showStatus("NOT CONNECTED", "VPN tunnel stopped.")
                else showStatus("DISCONNECT ERROR", if (stillUp) "Tunnel may still be active. Please try again." else "Tunnel is down.")
                connect.text = if (stillUp) "⏻\nDISCONNECT" else "⏻\nCONNECT"; connect.isEnabled = true
            }
        }.start()
    }

    private fun showStatus(title: String, message: String) {
        status.text = title; detail.text = message
        status.setTextColor(if (title == "CONNECTED") P.green else if (title.contains("FAILED") || title.contains("ERROR") || title.contains("DENIED")) P.red else if (title.contains("LOST") || title.contains("NOT VERIFIED")) P.amber else P.text)
    }

    private fun renderProfiles() {
        if (!::list.isInitialized) return
        list.removeAllViews(); count.text = profiles.size.toString() + " LOCATIONS"
        if (profiles.isEmpty()) {
            list.addView(label("No locations available yet", 16f, P.text, true), margin(12, 4))
            list.addView(label("Tap Import WireGuard .conf files below to load your servers.", 13f, P.muted), margin(0, 8))
            selectedText.text = "No locations available"; return
        }
        profiles.forEachIndexed { index, profile ->
            val active = index == selected
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(11), dp(12), dp(11))
                background = rounded(if (active) P.raised else P.panel, 15, if (active) P.blue else P.stroke)
                setOnClickListener {
                    if (!connected) { selected = index; renderProfiles() }
                    else Toast.makeText(this@MainActivity, "Disconnect before changing servers.", Toast.LENGTH_SHORT).show()
                }
            }
            row.addView(label(profile.flag, 23f, P.text), LinearLayout.LayoutParams(dp(42), dp(38)).apply { gravity = Gravity.CENTER_VERTICAL })
            val details = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(label(profile.name, 15f, P.text, true)); addView(label(profile.server, 12f, P.muted), margin(3, 0)) }
            row.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(label(if (active) "SELECTED" else "SELECT", 11f, if (active) P.cyan else P.muted, true))
            list.addView(row, margin(0, 7))
        }
        selectedText.text = "Selected: " + profiles[selected].name
    }

    private fun label(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif", Typeface.BOLD)
        setLineSpacing(dp(2).toFloat(), 1f); includeFontPadding = false
    }
    private fun pill(value: String, fill: Int, color: Int) = TextView(this).apply {
        text = value; textSize = 9f; letterSpacing = 0.04f; setTextColor(color); gravity = Gravity.CENTER
        setPadding(dp(10), dp(8), dp(10), dp(8)); background = rounded(fill, 50, P.stroke)
    }
    private fun button(value: String, fill: Int) = TextView(this).apply {
        text = value; textSize = 16f; gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD; setTextColor(Color.WHITE)
        setPadding(dp(14), dp(14), dp(14), dp(14)); background = rounded(fill, 15, if (fill == P.blue) P.blue else P.stroke)
    }
    private fun rounded(fill: Int, radius: Int, stroke: Int) = GradientDrawable().apply { setColor(fill); cornerRadius = dp(radius).toFloat(); setStroke(dp(1), stroke) }
    private fun margin(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top); bottomMargin = dp(bottom) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    companion object { private const val VPN_PERMISSION = 4102; private const val IMPORT_CONFIG = 4101 }
}
