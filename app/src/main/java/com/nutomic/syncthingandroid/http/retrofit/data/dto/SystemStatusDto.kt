package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class SystemStatusDto(
    val myID: String = "",
    val urVersionMax: Int = 0,
    val sys: Long = 0L,
    val uptime: Long = 0L,
    val discoveryMethods: Int = 0,
    val discoveryErrors: Map<String, String> = emptyMap(),
)
