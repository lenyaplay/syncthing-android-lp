package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class PatchGuiConfigDto(
    val address: String? = null,
    val user: String? = null,
    val password: String? = null,
    val theme: String? = null,
) {
    fun isEmpty(): Boolean = address == null && user == null && password == null && theme == null
}
