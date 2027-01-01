package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class RemoteIgnoredDeviceDto(
    val deviceID: String,
    val time: String = "",
    val name: String = "",
    val address: String = "",
)
