package com.nutomic.syncthingandroid.http.retrofit.data.mapper

import com.nutomic.syncthingandroid.http.retrofit.data.dto.GuiConfigDto
import com.nutomic.syncthingandroid.model.Gui

fun Gui.toGuiConfigDto(): GuiConfigDto =
    GuiConfigDto(
        enabled = enabled,
        address = address.orEmpty().ifEmpty { "127.0.0.1:8384" },
        unixSocketPermissions = unixSocketPermissions.orEmpty(),
        user = user.orEmpty(),
        password = password.orEmpty(),
        authMode = authMode.orEmpty(),
        useTLS = useTLS,
        apiKey = apiKey.orEmpty(),
        insecureAdminAccess = insecureAdminAccess,
        theme = theme.orEmpty().ifEmpty { "default" },
        insecureSkipHostcheck = insecureSkipHostcheck,
        insecureAllowFrameLoading = insecureAllowFrameLoading,
        sendBasicAuthPrompt = sendBasicAuthPrompt,
        metricsWithoutAuth = metricsWithoutAuth,
        sessionCookieDurationS = sessionCookieDurationS,
        sessionCookiePath = sessionCookiePath.orEmpty().ifEmpty { "/" },
    )
