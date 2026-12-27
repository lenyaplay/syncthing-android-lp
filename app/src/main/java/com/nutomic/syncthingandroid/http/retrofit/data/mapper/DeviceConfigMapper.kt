package com.nutomic.syncthingandroid.http.retrofit.data.mapper

import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.IgnoredFolderDto
import com.nutomic.syncthingandroid.model.Device
import com.nutomic.syncthingandroid.model.IgnoredFolder

fun Device.toDeviceConfigDto(): DeviceConfigDto =
    DeviceConfigDto(
        deviceID = deviceID.orEmpty(),
        name = name.orEmpty(),
        addresses = addresses.orEmpty().filterNotNull(),
        compression = compression.orEmpty().ifEmpty { "metadata" },
        certName = certName.orEmpty(),
        introducer = introducer,
        skipIntroductionRemovals = skipIntroductionRemovals,
        introducedBy = introducedBy.orEmpty(),
        paused = paused,
        allowedNetworks = allowedNetworks.orEmpty().filterNotNull(),
        autoAcceptFolders = autoAcceptFolders,
        maxSendKbps = maxSendKbps ?: 0,
        maxRecvKbps = maxRecvKbps ?: 0,
        ignoredFolders = ignoredFolders.orEmpty().filterNotNull().map { it.toDto() },
        maxRequestKiB = maxRequestKiB,
        untrusted = untrusted,
        remoteGUIPort = remoteGUIPort,
        numConnections = numConnections ?: 0,
        group = group.orEmpty(),
    )

private fun IgnoredFolder.toDto(): IgnoredFolderDto =
    IgnoredFolderDto(
        id = id.orEmpty(),
        label = label.orEmpty(),
        time = time.orEmpty(),
    )
