package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class SystemConnectionsDto(
    val connections: Map<String, DeviceConnectionDto> = emptyMap(),
    val total: DeviceConnectionDto = DeviceConnectionDto(),
)

@Serializable
data class DeviceConnectionDto(
    val address: String = "",
    val at: String = "",
    val clientVersion: String = "",
    val connected: Boolean = false,
    val paused: Boolean = false,
    val isLocal: Boolean = false,
    val type: String = "",
    val inBytesTotal: Long = 0L,
    val outBytesTotal: Long = 0L,
    val crypto: String = "",
    val startedAt: String = "",
)
