package com.nutomic.syncthingandroid.http.retrofit.data.dto

import com.nutomic.syncthingandroid.service.Constants
import java.net.MalformedURLException
import java.net.URL
import kotlinx.serialization.Serializable

@Serializable
data class GuiConfigDto(
    val enabled: Boolean = true,
    val address: String = "127.0.0.1:8384",
    val unixSocketPermissions: String = "",
    val user: String = "",
    val password: String = "",
    val authMode: String = "",
    val useTLS: Boolean = false,
    val apiKey: String = "",
    val insecureAdminAccess: Boolean = false,
    val theme: String = "default",
    val debugging: Boolean = false,
    val insecureSkipHostcheck: Boolean = false,
    val insecureAllowFrameLoading: Boolean = false,
    val sendBasicAuthPrompt: Boolean = false,
    val metricsWithoutAuth: Boolean = false,
    val sessionCookieDurationS: Int = 604800,
    val sessionCookiePath: String = "/",
) {
    /**
     * TCP bind host extracted from [address]:
     * - `null`: [address] is empty or a Unix socket path (`/...` or `unix://...`), i.e. not a TCP address.
     * - `""`: Go wildcard syntax (`:8384`), binding all network interfaces.
     * - Non-empty: explicit IPv4, hostname, bracketed IPv6 (`[::1]`, `[::]`), or unbracketed IPv6 literal.
     */
    val bindHost: String?
        get() = parseHostPort().first

    val bindPort: Int
        get() = parseHostPort().second

    val isRemoteAccess: Boolean
        get() = bindHost?.let { it.lowercase() !in LOCAL_BIND_ADDRESSES } ?: false

    /**
     * Builds the HTTP(S) URL for the local Syncthing Web GUI from [address].
     */
    @JvmOverloads
    fun buildWebGuiUrl(useHttps: Boolean = Constants.osSupportsTLS12()): URL {
        val urlProtocol = if (useHttps) "https" else "http"
        return try {
            URL("$urlProtocol://$address")
        } catch (e: MalformedURLException) {
            throw RuntimeException("Failed to parse web interface URL", e)
        }
    }

    /**
     * Builds a new `gui.address` with [port], preserving the current bind host (including Go's
     * `":port"` wildcard, IPv6 brackets, or a custom LAN IP). Falls back to [BIND_LOCALHOST] if the
     * current address has no TCP host (empty or Unix socket).
     */
    fun addressWithPort(port: Int): String {
        val host = bindHost ?: BIND_LOCALHOST
        return "$host:$port"
    }

    /**
     * Builds a new `gui.address` toggling between [BIND_ALL] and [BIND_LOCALHOST] while keeping
     * [bindPort].
     */
    fun addressWithRemoteAccess(enabled: Boolean): String {
        val host = if (enabled) BIND_ALL else BIND_LOCALHOST
        return "$host:$bindPort"
    }

    /**
     * Splits [address] into `(host, port)`.
     *
     * Handles IPv4/hostnames (`host:port`), bracketed IPv6 (`[::1]:port`), unbracketed IPv6
     * literals without a port (`::1`, `fe80::1`), Go wildcards (`:port` -> `host = ""`), and
     * non-TCP values (empty, `/...`, or `unix://...` -> `host = null`). Missing or invalid ports
     * fall back to [Constants.DEFAULT_WEBGUI_TCP_PORT].
     */
    private fun parseHostPort(): Pair<String?, Int> {
        val trimmed = address.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.startsWith("unix://")) {
            return null to Constants.DEFAULT_WEBGUI_TCP_PORT
        }
        if (trimmed.startsWith("[")) {
            val closingBracket = trimmed.indexOf(']')
            if (closingBracket == -1) return trimmed to Constants.DEFAULT_WEBGUI_TCP_PORT
            val host = trimmed.substring(0, closingBracket + 1)
            val afterBracket = trimmed.substring(closingBracket + 1)
            val port = afterBracket.takeIf { it.startsWith(":") }?.substring(1)?.toIntOrNull()
            return host to (port ?: Constants.DEFAULT_WEBGUI_TCP_PORT)
        }
        val firstColon = trimmed.indexOf(':')
        val lastColon = trimmed.lastIndexOf(':')
        // Unbracketed IPv6 literal without port has multiple colons.
        if (firstColon == -1 || firstColon != lastColon) {
            return trimmed to Constants.DEFAULT_WEBGUI_TCP_PORT
        }
        val host = trimmed.substring(0, lastColon)
        val port = trimmed.substring(lastColon + 1).toIntOrNull() ?: Constants.DEFAULT_WEBGUI_TCP_PORT
        return host to port
    }

    companion object {
        @JvmField val DEFAULT = GuiConfigDto()
        const val BIND_ALL = "0.0.0.0"
        const val BIND_LOCALHOST = "127.0.0.1"
        private val LOCAL_BIND_ADDRESSES = setOf("127.0.0.1", "localhost", "[::1]")
    }
}
