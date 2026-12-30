package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class CreateDeviceConfigDto(
    val deviceID: String,
    val name: String? = null,
    val addresses: List<String>? = null,
    val compression: String? = null,
    val introducer: Boolean? = null,
    val autoAcceptFolders: Boolean? = null,
    val paused: Boolean? = null,
    val untrusted: Boolean? = null,
)
