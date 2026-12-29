package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class PatchOptionsConfigDto(
    val listenAddresses: List<String>? = null,
    val globalAnnounceServers: List<String>? = null,
    val globalAnnounceEnabled: Boolean? = null,
    val localAnnounceEnabled: Boolean? = null,
    val maxSendKbps: Int? = null,
    val maxRecvKbps: Int? = null,
    val relaysEnabled: Boolean? = null,
    val natEnabled: Boolean? = null,
    val urAccepted: Int? = null,
    val crashReportingEnabled: Boolean? = null,
) {
    fun isEmpty(): Boolean =
        listenAddresses == null &&
            globalAnnounceServers == null &&
            globalAnnounceEnabled == null &&
            localAnnounceEnabled == null &&
            maxSendKbps == null &&
            maxRecvKbps == null &&
            relaysEnabled == null &&
            natEnabled == null &&
            urAccepted == null &&
            crashReportingEnabled == null
}
