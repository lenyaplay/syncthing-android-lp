package com.nutomic.syncthingandroid.device

import com.google.common.io.BaseEncoding
import com.nutomic.syncthingandroid.util.Luhn
import java.util.Locale

/**
 * Pure-Kotlin validation and canonicalization for Syncthing device IDs and address lists.
 *
 * Matches Syncthing's `lib/protocol/deviceid.go` rules and legacy `Device.checkDeviceAddresses()`,
 * without Android `TextUtils` / `Log` dependencies so it can be unit-tested directly on the JVM.
 */
object DeviceValidator {

    private val SCHEME_REGEX = Regex("^(tcp[46]?|quic[46]?|relay)://.*$")

    /**
     * Validates [rawDeviceId] and returns its canonical 63-character Syncthing representation
     * (`XXXXXXX-XXXXXXX-...-XXXXXXX`), or `null` if invalid.
     */
    fun normalizeDeviceId(rawDeviceId: String): String? {
        val trimmed = rawDeviceId.trim()
        if (trimmed.isEmpty()) return null

        // Normalize per Syncthing's deviceid.go: strip '=', uppercase, untypeoify, unchunkify.
        val cleaned =
            trimmed
                .replace("=", "")
                .uppercase(Locale.ROOT)
                .replace('1', 'I')
                .replace('0', 'O')
                .replace('8', 'B')
                .replace("-", "")
                .replace(" ", "")
                .replace("\n", "")
                .replace("\r", "")
                .replace("\t", "")

        val base32Payload =
            when (cleaned.length) {
                56 -> unluhnify(cleaned) ?: return null
                52 -> cleaned
                else -> return null
            }

        val decoded =
            try {
                BaseEncoding.base32().decode("$base32Payload====")
            } catch (_: IllegalArgumentException) {
                return null
            }
        if (decoded.size != 32) return null

        val canonical52 = BaseEncoding.base32().omitPadding().encode(decoded)
        val withLuhn = luhnify(canonical52) ?: return null
        return withLuhn.chunked(7).joinToString("-")
    }

    fun isValidDeviceId(rawDeviceId: String): Boolean = normalizeDeviceId(rawDeviceId) != null

    fun areValidDeviceAddresses(addresses: List<String>): Boolean {
        if (addresses.isEmpty()) return false
        return addresses.all(::isValidDeviceAddress)
    }

    fun isValidDeviceAddress(address: String): Boolean {
        if (address == DeviceDraft.DEFAULT_ADDRESS) return true
        if (!SCHEME_REGEX.matches(address)) return false

        val parts = address.split("://")
        if (parts.size != 2 || parts[1].isEmpty()) return false

        return isValidHostAndOptionalPort(parts[1])
    }

    private fun isValidHostAndOptionalPort(authorityAndRest: String): Boolean {
        // Strip query/path suffix before checking host:port (e.g. relay://host:22067/?id=...).
        val hostPort = authorityAndRest.substringBefore('/').substringBefore('?')
        if (hostPort.isEmpty()) return false
        if (hostPort.endsWith(":") || hostPort.endsWith("]:")) return false

        return if (hostPort.startsWith("[")) {
            val closingBracket = hostPort.indexOf(']')
            if (closingBracket <= 1) return false
            val afterBracket = hostPort.substring(closingBracket + 1)
            when {
                afterBracket.isEmpty() -> true
                afterBracket.startsWith(":") -> isValidPort(afterBracket.substring(1))
                else -> false
            }
        } else {
            val colonIndex = hostPort.indexOf(':')
            if (colonIndex == -1) {
                true
            } else {
                // Reject empty host (e.g. ":4000") or multiple colons outside IPv6 brackets.
                if (colonIndex == 0 || hostPort.indexOf(':', colonIndex + 1) != -1) return false
                isValidPort(hostPort.substring(colonIndex + 1))
            }
        }
    }

    private fun isValidPort(portText: String): Boolean {
        if (portText.isEmpty() || !portText.all { it in '0'..'9' }) return false
        val port = portText.toIntOrNull() ?: return false
        return port in 1..65535
    }

    private fun unluhnify(normalized56: String): String? {
        val bytesIn = normalized56.toByteArray(Charsets.US_ASCII)
        if (bytesIn.size != 56) return null
        val res = ByteArray(52)
        val luhn = Luhn()
        for (i in 0 until 4) {
            val chunk = bytesIn.copyOfRange(i * 14, i * 14 + 13)
            System.arraycopy(chunk, 0, res, i * 13, 13)
            val checkDigit = luhn.generate(chunk) ?: return null
            if (normalized56.substring(i * 14 + 13, i * 14 + 14) != checkDigit) {
                return null
            }
        }
        return String(res, Charsets.US_ASCII)
    }

    private fun luhnify(canonical52: String): String? {
        if (canonical52.length != 52) return null
        val luhn = Luhn()
        return buildString(56) {
            for (i in 0 until 4) {
                val group = canonical52.substring(i * 13, (i + 1) * 13)
                val checkDigit = luhn.generate(group.toByteArray(Charsets.US_ASCII)) ?: return null
                append(group)
                append(checkDigit)
            }
        }
    }
}
