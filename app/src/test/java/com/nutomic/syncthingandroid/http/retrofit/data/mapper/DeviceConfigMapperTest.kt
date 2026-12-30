package com.nutomic.syncthingandroid.http.retrofit.data.mapper

import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateDeviceConfigDto
import com.nutomic.syncthingandroid.model.Device
import org.junit.Test

class DeviceConfigMapperTest {

    @Test
    fun toDeviceConfigDto_blankCompressionFallsBackToMetadata() {
        val legacy =
            Device().apply {
                deviceID = "DEV-1"
                compression = "   "
            }

        val dto = legacy.toDeviceConfigDto()

        assertThat(dto.compression).isEqualTo("metadata")
    }

    @Test
    fun createDeviceConfigDto_toLegacyDevice_ignoresBlankCompression() {
        val create =
            CreateDeviceConfigDto(
                deviceID = "DEV-NEW",
                compression = "   ",
            )

        val legacy = create.toLegacyDevice()

        assertThat(legacy.compression).isEqualTo("metadata")
    }
}
