package com.nutomic.syncthingandroid.http.retrofit

import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.model.Gui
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

    /** Verifies S2-Bug1: Gui.getBindPort()/getBindAddress() parse IPv6 and wildcard addresses. */
    @Test
    fun guiGetBindPort_parsesIpv6AndWildcardAddresses() {
        val ipv6Loopback = Gui().apply { address = "[::1]:8385" }
        assertThat(ipv6Loopback.bindAddress).isEqualTo("[::1]")
        assertThat(ipv6Loopback.bindPort).isEqualTo("8385")

        val ipv6Wildcard = Gui().apply { address = "[::]:8386" }
        assertThat(ipv6Wildcard.bindAddress).isEqualTo("[::]")
        assertThat(ipv6Wildcard.bindPort).isEqualTo("8386")

        val goWildcard = Gui().apply { address = ":8387" }
        assertThat(goWildcard.bindAddress).isEqualTo("")
        assertThat(goWildcard.bindPort).isEqualTo("8387")

        // Verifies P1-Bug8: unbracketed IPv6 without port and unix:// sockets stay intact.
        val unbracketedIpv6 = Gui().apply { address = "::1" }
        assertThat(unbracketedIpv6.bindAddress).isEqualTo("::1")
        assertThat(unbracketedIpv6.bindPort).isEqualTo("")

        val linkLocalIpv6 = Gui().apply { address = "fe80::1" }
        assertThat(linkLocalIpv6.bindAddress).isEqualTo("fe80::1")
        assertThat(linkLocalIpv6.bindPort).isEqualTo("")

        val unixSocket = Gui().apply { address = "unix:///tmp/syncthing.sock" }
        assertThat(unixSocket.bindAddress).isEqualTo("unix:///tmp/syncthing.sock")
        assertThat(unixSocket.bindPort).isEqualTo("")
    }
}
