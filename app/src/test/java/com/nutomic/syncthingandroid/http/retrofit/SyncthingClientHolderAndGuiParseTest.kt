package com.nutomic.syncthingandroid.http.retrofit

import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.dto.GuiConfigDto
import com.nutomic.syncthingandroid.service.Constants
import kotlinx.serialization.json.Json
import org.junit.Test
import java.net.URL

class SyncthingClientHolderAndGuiParseTest {

    /** Verifies S2-Bug1: Go wildcard `:port` and `0.0.0.0:port` normalize to `127.0.0.1:port`. */
    @Test
    fun normalizeWildcardHost_rewritesGoWildcardAndIpv4WildcardToLoopback() {
        assertThat(SyncthingClientHolder.normalizeWildcardHost(URL("https://:8384")).toString())
            .isEqualTo("https://127.0.0.1:8384")
        assertThat(
                SyncthingClientHolder.normalizeWildcardHost(URL("https://0.0.0.0:8385")).toString(),
            )
            .isEqualTo("https://127.0.0.1:8385")
    }

    /** Verifies S2-Bug1: IPv6 wildcard `[::]` normalizes to `[::1]` while `[::1]` is preserved. */
    @Test
    fun normalizeWildcardHost_rewritesIpv6WildcardAndPreservesLoopback() {
        assertThat(
                SyncthingClientHolder.normalizeWildcardHost(URL("https://[::]:8385")).toString(),
            )
            .isEqualTo("https://[::1]:8385")
        assertThat(
                SyncthingClientHolder.normalizeWildcardHost(URL("https://[::1]:8385")).toString(),
            )
            .isEqualTo("https://[::1]:8385")
    }

    /** Verifies S2-Bug1 & P1-Bug8: GuiConfigDto parses IPv6, wildcards, and unix:// sockets. */
    @Test
    fun guiConfigDto_parsesIpv6WildcardAndUnixAddresses() {
        val ipv6Loopback = GuiConfigDto(address = "[::1]:8385")
        assertThat(ipv6Loopback.bindHost).isEqualTo("[::1]")
        assertThat(ipv6Loopback.bindPort).isEqualTo(8385)

        val ipv6Wildcard = GuiConfigDto(address = "[::]:8386")
        assertThat(ipv6Wildcard.bindHost).isEqualTo("[::]")
        assertThat(ipv6Wildcard.bindPort).isEqualTo(8386)

        val goWildcard = GuiConfigDto(address = ":8387")
        assertThat(goWildcard.bindHost).isEqualTo("")
        assertThat(goWildcard.bindPort).isEqualTo(8387)

        // Unbracketed IPv6 without port and unix:// sockets must not misparse host/port.
        val unbracketedIpv6 = GuiConfigDto(address = "::1")
        assertThat(unbracketedIpv6.bindHost).isEqualTo("::1")
        assertThat(unbracketedIpv6.bindPort).isEqualTo(Constants.DEFAULT_WEBGUI_TCP_PORT)

        val linkLocalIpv6 = GuiConfigDto(address = "fe80::1")
        assertThat(linkLocalIpv6.bindHost).isEqualTo("fe80::1")
        assertThat(linkLocalIpv6.bindPort).isEqualTo(Constants.DEFAULT_WEBGUI_TCP_PORT)

        val unixSocket = GuiConfigDto(address = "unix:///tmp/syncthing.sock")
        assertThat(unixSocket.bindHost).isNull()
        assertThat(unixSocket.bindPort).isEqualTo(Constants.DEFAULT_WEBGUI_TCP_PORT)
    }

    /** Verifies Option B long-poll setup: reconfigure exposes a dedicated eventsApi and clears it offline. */
    @Test
    fun reconfigure_exposesEventsApiAndClearsOnOffline() {
        val holder = SyncthingClientHolder(Json { ignoreUnknownKeys = true })
        assertThat(holder.eventsApi).isNull()

        holder.reconfigure(URL("http://127.0.0.1:8384"), "test-key")
        assertThat(holder.eventsApi).isNotNull()
        assertThat(holder.onlineOrNull?.eventsApi).isNotNull()

        holder.markOffline()
        assertThat(holder.eventsApi).isNull()
    }
}
