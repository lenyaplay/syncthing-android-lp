package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class DbCompletionDto(
    val completion: Double = 0.0,
    val needBytes: Double = 0.0,
    val remoteState: String = "",
)
