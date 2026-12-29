package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class PatchDeviceConfigDto(
    val name: String? = null,
) {
    fun isEmpty(): Boolean = name == null
}
