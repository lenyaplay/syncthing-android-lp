package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class SystemStatusDto(
    val myID: String = "",
    val urVersionMax: Int = 0,
)
