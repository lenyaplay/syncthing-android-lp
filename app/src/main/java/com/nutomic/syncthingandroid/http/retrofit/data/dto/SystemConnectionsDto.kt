package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class SystemConnectionsDto(
    val connections: Map<String, DeviceConnectionDto> = emptyMap(),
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
)
