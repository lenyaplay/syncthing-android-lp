package com.nutomic.syncthingandroid.http.retrofit.data.mapper

import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateDeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.IgnoredFolderDto
import com.nutomic.syncthingandroid.model.Device
import com.nutomic.syncthingandroid.model.IgnoredFolder

fun Device.toDeviceConfigDto(): DeviceConfigDto =
    DeviceConfigDto(
        deviceID = deviceID.orEmpty(),
        name = name.orEmpty(),
        addresses = addresses.orEmpty().filterNotNull(),
        compression = compression.orEmpty().ifBlank { "metadata" },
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

fun DeviceConfigDto.toLegacyDevice(): Device =
    Device().also { d ->
        d.deviceID = deviceID
        d.name = name
        d.addresses = ArrayList(addresses)
        compression.takeIf { it.isNotBlank() }?.let { d.compression = it }
        d.certName = certName
        d.introducer = introducer
        d.skipIntroductionRemovals = skipIntroductionRemovals
        d.introducedBy = introducedBy
        d.paused = paused
        d.allowedNetworks = ArrayList(allowedNetworks)
        d.autoAcceptFolders = autoAcceptFolders
        d.maxSendKbps = maxSendKbps
        d.maxRecvKbps = maxRecvKbps
        d.ignoredFolders =
            ArrayList(
                ignoredFolders.map { f ->
                    IgnoredFolder().apply {
                        id = f.id
                        label = f.label
                        time = f.time
                    }
                },
            )
        d.maxRequestKiB = maxRequestKiB
        d.untrusted = untrusted
        d.remoteGUIPort = remoteGUIPort
        d.numConnections = numConnections
        d.group = group
    }

fun CreateDeviceConfigDto.toLegacyDevice(): Device =
    Device().also { d ->
        d.deviceID = deviceID
        name?.let { d.name = it }
        d.addresses = ArrayList(addresses?.takeIf { it.isNotEmpty() } ?: listOf("dynamic"))
        compression?.takeIf { it.isNotBlank() }?.let { d.compression = it }
        introducer?.let { d.introducer = it }
        autoAcceptFolders?.let { d.autoAcceptFolders = it }
        paused?.let { d.paused = it }
        untrusted?.let { d.untrusted = it }
        d.allowedNetworks = ArrayList()
        d.ignoredFolders = ArrayList()
    }
