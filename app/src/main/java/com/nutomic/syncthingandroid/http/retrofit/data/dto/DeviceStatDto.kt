package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class DeviceStatDto(
    val lastSeen: String = "",
)
