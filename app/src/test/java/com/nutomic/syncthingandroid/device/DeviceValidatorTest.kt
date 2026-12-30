package com.nutomic.syncthingandroid.device

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class DeviceValidatorTest {

    @Test
    fun normalizeDeviceId_canonicalizesLowercaseDashless52CharAndTypoIds() {
        // 32 zero bytes -> 52 'A' chars -> 4 groups of 13 'A's + Luhn check digit 'A' -> 56 'A's.
        val canonical =
            "AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA-AAAAAAA"
        val lowercaseDashless = "a".repeat(56)
        val fiftyTwoChar = "a".repeat(52)
        val paddedSpaces = "  ${"aaaaaaa ".repeat(8)}  "
        val lineWrapped = "${"AAAAAAA-".repeat(4)}\n${"AAAAAAA-".repeat(3)}AAAAAAA"

        assertThat(DeviceValidator.normalizeDeviceId(canonical)).isEqualTo(canonical)
        assertThat(DeviceValidator.normalizeDeviceId(lowercaseDashless)).isEqualTo(canonical)
        assertThat(DeviceValidator.normalizeDeviceId(fiftyTwoChar)).isEqualTo(canonical)
        assertThat(DeviceValidator.normalizeDeviceId(paddedSpaces)).isEqualTo(canonical)
        assertThat(DeviceValidator.normalizeDeviceId(lineWrapped)).isEqualTo(canonical)

        // Verify 0->O, 1->I, 8->B untypeoify on a valid 52-char base32 payload (32 bytes of 0xFF -> '7'*51 + '4').
        // Use a real 52-char payload with O, I, B: encode 32 bytes whose base32 contains O, I, B.
        val baseWithOib = "OIB" + "A".repeat(49)
        val expectedCanonical = DeviceValidator.normalizeDeviceId(baseWithOib)
        assertThat(expectedCanonical).isNotNull()
        val typoVersion = "018" + "a".repeat(49)
        assertThat(DeviceValidator.normalizeDeviceId(typoVersion)).isEqualTo(expectedCanonical)

        // Bad check digit must be rejected.
        val badLuhn = "A".repeat(55) + "B"
        assertThat(DeviceValidator.normalizeDeviceId(badLuhn)).isNull()
    }

    @Test
    fun isValidDeviceAddress_rejectsLeadingPlusInPort() {
        assertThat(DeviceValidator.isValidDeviceAddress("tcp://example.com:+22000")).isFalse()
        assertThat(DeviceValidator.isValidDeviceAddress("tcp://[::1]:+22000")).isFalse()
        assertThat(DeviceValidator.isValidDeviceAddress("quic://10.0.0.1:+80")).isFalse()
        assertThat(DeviceValidator.isValidDeviceAddress("tcp://example.com:22000")).isTrue()
        assertThat(DeviceValidator.isValidDeviceAddress("tcp://[::1]:22000")).isTrue()
    }
}
