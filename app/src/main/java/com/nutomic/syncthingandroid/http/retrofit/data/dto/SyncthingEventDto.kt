package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * Raw envelope returned by `GET /rest/events`.
 *
 * [data] is kept as [JsonElement] so a single event with an unexpected payload schema does not
 * fail deserialization of the whole batch.
 */
@Serializable
data class SyncthingEventDto(
    val id: Long = 0L,
    val globalID: Long = 0L,
    val type: String = "",
    val time: String = "",
    val data: JsonElement? = null,
)
