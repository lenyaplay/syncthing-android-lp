package com.nutomic.syncthingandroid.http.retrofit.data.dto

import com.nutomic.syncthingandroid.service.Constants
import kotlinx.serialization.Serializable

@Serializable
data class GuiConfigDto(
    val enabled: Boolean = true,
    val address: String = "127.0.0.1:8384",
    val unixSocketPermissions: String = "",
    val user: String = "",
    val password: String = "",
    val authMode: String = "",
    val useTLS: Boolean = false,
    val apiKey: String = "",
    val insecureAdminAccess: Boolean = false,
    val theme: String = "default",
    val debugging: Boolean = false,
    val insecureSkipHostcheck: Boolean = false,
    val insecureAllowFrameLoading: Boolean = false,
    val sendBasicAuthPrompt: Boolean = false,
    val metricsWithoutAuth: Boolean = false,
    val sessionCookieDurationS: Int = 604800,
    val sessionCookiePath: String = "/",
) {
    val bindAddress: String
        get() = address.substringBeforeLast(":", "")

    val bindPort: Int
        get() =
            address.substringAfterLast(":", "").toIntOrNull() ?: Constants.DEFAULT_WEBGUI_TCP_PORT

    val isRemoteAccess: Boolean
        get() = bindAddress != BIND_LOCALHOST

    companion object {
        const val BIND_ALL = "0.0.0.0"
        const val BIND_LOCALHOST = "127.0.0.1"
    }
}
