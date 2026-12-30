package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class DiscoveredDeviceDto(
    val addresses: List<String> = emptyList(),
)
