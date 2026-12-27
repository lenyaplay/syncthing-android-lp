package com.nutomic.syncthingandroid.http.retrofit.data.mapper

import com.nutomic.syncthingandroid.http.retrofit.data.dto.CreateFolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderDeviceDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.MinDiskFreeDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.VersioningDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.XattrFilterDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.XattrFilterEntryDto
import com.nutomic.syncthingandroid.model.Folder
import com.nutomic.syncthingandroid.model.SharedWithDevice
import kotlin.collections.forEach
import kotlin.collections.orEmpty

fun Folder.toFolderConfigDto(): FolderConfigDto =
    FolderConfigDto(
        id = id.orEmpty(),
        label = label.orEmpty(),
        filesystemType = filesystemType.orEmpty().ifEmpty { "basic" },
        path = path.orEmpty(),
        type = type.orEmpty().ifEmpty { "sendreceive" },
        devices = sharedWithDevices.orEmpty().mapNotNull { it?.toDtoOrNull() },
        group = group.orEmpty(),
        rescanIntervalS = rescanIntervalS,
        fsWatcherEnabled = fsWatcherEnabled,
        fsWatcherDelayS = fsWatcherDelayS.toString().toDouble(),
        fsWatcherTimeoutS = fsWatcherTimeoutS.toString().toDouble(),
        ignorePerms = ignorePerms,
        autoNormalize = autoNormalize,
        minDiskFree = minDiskFree?.toDto() ?: MinDiskFreeDto(),
        versioning = versioning?.toDto() ?: VersioningDto(),
        copiers = copiers,
        pullerMaxPendingKiB = pullerMaxPendingKiB,
        hashers = hashers,
        order = order.orEmpty().ifEmpty { "random" },
        ignoreDelete = ignoreDelete,
        scanProgressIntervalS = scanProgressIntervalS,
        pullerPauseS = pullerPauseS,
        pullerDelayS = pullerDelayS.toString().toDouble(),
        maxConflicts = maxConflicts,
        disableSparseFiles = disableSparseFiles,
        paused = paused,
        markerName = markerName.orEmpty().ifEmpty { ".stfolder" },
        copyOwnershipFromParent = copyOwnershipFromParent ?: false,
        modTimeWindowS = modTimeWindowS,
        maxConcurrentWrites = maxConcurrentWrites,
        disableFsync = disableFsync ?: false,
        blockPullOrder = blockPullOrder.orEmpty().ifEmpty { "standard" },
        copyRangeMethod = copyRangeMethod.orEmpty().ifEmpty { "standard" },
        caseSensitiveFS = caseSensitiveFS ?: false,
        junctionsAsDirs = junctionsAsDirs,
        syncOwnership = syncOwnership ?: false,
        sendOwnership = sendOwnership ?: false,
        syncXattrs = syncXattrs ?: false,
        sendXattrs = sendXattrs ?: false,
        blockIndexing = blockIndexing ?: true,
        xattrFilter = xattrFilter?.toDto() ?: XattrFilterDto(),
    )

private fun SharedWithDevice.toDtoOrNull(): FolderDeviceDto? {
    val safeId = deviceID?.takeIf { it.isNotEmpty() } ?: return null
    return FolderDeviceDto(
        deviceID = safeId,
        introducedBy = introducedBy.orEmpty(),
        encryptionPassword = encryptionPassword.orEmpty(),
    )
}

private fun Folder.MinDiskFree.toDto(): MinDiskFreeDto =
    MinDiskFreeDto(
        value = value.toString().toDouble(),
        unit = unit.orEmpty().ifEmpty { "%" },
    )

private fun Folder.Versioning.toDto(): VersioningDto {
    val safeType = type.orEmpty()
    val safeParams =
        if (safeType.isEmpty()) {
            emptyMap()
        } else {
            buildMap {
                params?.forEach { (key, value) ->
                    if (key != null && value != null) put(key, value)
                }
            }
        }
    return VersioningDto(
        type = safeType,
        params = safeParams,
        cleanupIntervalS = cleanupIntervalS,
        fsPath = fsPath.orEmpty(),
        fsType = fsType.orEmpty().ifEmpty { "basic" },
    )
}

private fun Folder.XattrFilter.toDto(): XattrFilterDto =
    XattrFilterDto(
        entries =
            entries.orEmpty().filterNotNull().map {
                XattrFilterEntryDto(match = it.match.orEmpty(), permit = it.permit)
            },
        maxSingleEntrySize = maxSingleEntrySize,
        maxTotalSize = maxTotalSize,
    )


fun FolderConfigDto.toLegacyFolder(): Folder =
    Folder().also { f ->
        f.id = id
        f.label = label
        f.filesystemType = filesystemType
        f.path = path
        f.type = type
        devices.forEach { d ->
            f.addDevice(
                SharedWithDevice().apply {
                    deviceID = d.deviceID
                    introducedBy = d.introducedBy
                    encryptionPassword = d.encryptionPassword
                },
            )
        }
        f.group = group
        f.rescanIntervalS = rescanIntervalS
        f.fsWatcherEnabled = fsWatcherEnabled
        f.fsWatcherDelayS = fsWatcherDelayS.toFloat()
        f.fsWatcherTimeoutS = fsWatcherTimeoutS.toFloat()
        f.ignorePerms = ignorePerms
        f.autoNormalize = autoNormalize
        f.minDiskFree = minDiskFree.toLegacy()
        f.versioning = versioning.toLegacy()
        f.copiers = copiers
        f.pullerMaxPendingKiB = pullerMaxPendingKiB
        f.hashers = hashers
        f.order = order
        f.ignoreDelete = ignoreDelete
        f.scanProgressIntervalS = scanProgressIntervalS
        f.pullerPauseS = pullerPauseS
        f.pullerDelayS = pullerDelayS.toFloat()
        f.maxConflicts = maxConflicts
        f.disableSparseFiles = disableSparseFiles
        f.paused = paused
        f.markerName = markerName
        f.copyOwnershipFromParent = copyOwnershipFromParent
        f.modTimeWindowS = modTimeWindowS
        f.maxConcurrentWrites = maxConcurrentWrites
        f.disableFsync = disableFsync
        f.blockPullOrder = blockPullOrder
        f.copyRangeMethod = copyRangeMethod
        f.caseSensitiveFS = caseSensitiveFS
        f.junctionsAsDirs = junctionsAsDirs
        f.syncOwnership = syncOwnership
        f.sendOwnership = sendOwnership
        f.syncXattrs = syncXattrs
        f.sendXattrs = sendXattrs
        f.blockIndexing = blockIndexing
        f.xattrFilter = xattrFilter.toLegacy()
    }

fun CreateFolderConfigDto.toLegacyFolder(): Folder =
    Folder().also { f ->
        f.id = id
        f.path = path
        label?.let { f.label = it }
        type?.let { f.type = it }
        devices.orEmpty().forEach { d ->
            f.addDevice(
                SharedWithDevice().apply {
                    deviceID = d.deviceID
                    introducedBy = d.introducedBy
                    encryptionPassword = d.encryptionPassword
                },
            )
        }
        paused?.let { f.paused = it }
        ignorePerms?.let { f.ignorePerms = it }
        ignoreDelete?.let { f.ignoreDelete = it }
        rescanIntervalS?.let { f.rescanIntervalS = it }
        fsWatcherEnabled?.let { f.fsWatcherEnabled = it }
        fsWatcherDelayS?.let { f.fsWatcherDelayS = it.toFloat() }
        order?.let { f.order = it }
        hashers?.let { f.hashers = it }
        f.minDiskFree = minDiskFree?.toLegacy() ?: Folder.MinDiskFree()
        f.versioning = versioning?.toLegacy() ?: Folder.Versioning()
        group?.let { f.group = it }
    }

private fun MinDiskFreeDto.toLegacy(): Folder.MinDiskFree =
    Folder.MinDiskFree().also {
        it.value = value.toFloat()
        it.unit = unit
    }

private fun VersioningDto.toLegacy(): Folder.Versioning =
    Folder.Versioning().also {
        it.type = type
        it.params = if (type.isEmpty()) HashMap() else HashMap(params)
        it.cleanupIntervalS = cleanupIntervalS
        it.fsPath = fsPath
        it.fsType = fsType
    }

private fun XattrFilterDto.toLegacy(): Folder.XattrFilter =
    Folder.XattrFilter().also { filter ->
        filter.entries =
            ArrayList(
                entries.map { e ->
                    Folder.XattrFilterEntry().apply {
                        match = e.match
                        permit = e.permit
                    }
                },
            )
        filter.maxSingleEntrySize = maxSingleEntrySize
        filter.maxTotalSize = maxTotalSize
    }
