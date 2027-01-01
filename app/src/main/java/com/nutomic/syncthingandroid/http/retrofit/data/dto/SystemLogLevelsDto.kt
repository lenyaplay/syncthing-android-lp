package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class SystemLogLevelsDto(
    val packages: Map<String, String> = emptyMap(),
)
