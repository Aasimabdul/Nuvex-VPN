package com.nuvex.vpn

import android.content.Context
import android.net.VpnService
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.BufferedReader
import java.io.StringReader

/**
 * Thin adapter around WireGuard's maintained Android tunnel backend.
 *
 * The app must obtain a real, trusted WireGuard profile from its gateway service before
 * calling connect(). Never pass a fabricated profile or report a connection before the
 * backend confirms State.UP.
 */
class WireGuardEngine(context: Context) {
    private val appContext = context.applicationContext
    private val backend = GoBackend(appContext)
    private var activeTunnel: AppTunnel? = null

    /** Receives tunnel state changes (set by the foreground screen; cleared when it goes away). */
    @Volatile var stateListener: ((Tunnel.State) -> Unit)? = null
    /** Label of the server the active tunnel was started for. */
    @Volatile var activeLabel: String? = null
    /** Wall-clock time when the active tunnel was brought up. */
    @Volatile var startedAtMillis: Long = 0L
    /** True only after a WireGuard handshake with the server was observed for this tunnel. */
    @Volatile var verified: Boolean = false

    @Synchronized
    @Throws(Exception::class)
    fun connect(tunnelName: String, profileText: String, onStateChanged: (Tunnel.State) -> Unit) {
        require(tunnelName.matches(Regex("[A-Za-z0-9_=+.-]{1,15}"))) {
            "Invalid tunnel name"
        }
        check(VpnService.prepare(appContext) == null) {
            "Android VPN permission has not been granted"
        }
        require(profileText.isNotBlank()) { "No VPN profile was supplied" }
        check(activeTunnel == null || currentState() != Tunnel.State.UP) {
            "A VPN tunnel is already active"
        }

        val parsedConfig = Config.parse(BufferedReader(StringReader(profileText)))
        stateListener = onStateChanged
        verified = false
        val tunnel = AppTunnel(tunnelName) { state -> stateListener?.invoke(state) }
        // setState returns once the interface is up; that does not prove the server is reachable.
        // Callers must wait for latestHandshakeEpochMillis() before reporting "connected".
        backend.setState(tunnel, Tunnel.State.UP, parsedConfig)
        activeTunnel = tunnel
        startedAtMillis = System.currentTimeMillis()
    }

    @Synchronized
    @Throws(Exception::class)
    fun disconnect() {
        val tunnel = activeTunnel ?: return
        verified = false
        backend.setState(tunnel, Tunnel.State.DOWN, null)
        activeTunnel = null
        activeLabel = null
    }

    /** Newest handshake time (epoch millis) across peers of the active tunnel; 0 if none yet. */
    @Synchronized
    fun latestHandshakeEpochMillis(): Long {
        val tunnel = activeTunnel ?: return 0L
        val stats = backend.getStatistics(tunnel)
        var latest = 0L
        for (key in stats.peers()) {
            val peer = stats.peer(key) ?: continue
            latest = maxOf(latest, peer.latestHandshakeEpochMillis())
        }
        return latest
    }

    @Synchronized
    fun currentState(): Tunnel.State =
        activeTunnel?.let { backend.getState(it) } ?: Tunnel.State.DOWN

    companion object {
        @Volatile private var shared: WireGuardEngine? = null

        /** One engine per process so the tunnel state survives Activity re-creation. */
        fun shared(context: Context): WireGuardEngine =
            shared ?: synchronized(this) {
                shared ?: WireGuardEngine(context).also { shared = it }
            }
    }

    private class AppTunnel(
        private val tunnelName: String,
        private val stateListener: (Tunnel.State) -> Unit
    ) : Tunnel {
        override fun getName(): String = tunnelName

        override fun onStateChange(newState: Tunnel.State) {
            stateListener(newState)
        }
    }
}
