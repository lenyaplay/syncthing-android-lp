package com.nutomic.syncthingandroid.http.retrofit.data.mapper

import com.nutomic.syncthingandroid.http.retrofit.data.dto.MinDiskFreeDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.OptionsConfigDto
import com.nutomic.syncthingandroid.model.Options

fun Options.toOptionsConfigDto(): OptionsConfigDto =
    OptionsConfigDto(
        listenAddresses = listenAddresses?.filterNotNull().orEmpty().ifEmpty { listOf("default") },
        globalAnnounceServers =
            globalAnnounceServers?.filterNotNull().orEmpty().ifEmpty { listOf("default") },
        globalAnnounceEnabled = globalAnnounceEnabled,
        localAnnounceEnabled = localAnnounceEnabled,
        localAnnouncePort = localAnnouncePort,
        localAnnounceMCAddr = localAnnounceMCAddr.orEmpty().ifEmpty { "[ff12::8384]:21027" },
        maxSendKbps = maxSendKbps,
        maxRecvKbps = maxRecvKbps,
        reconnectionIntervalS = reconnectionIntervalS,
        relaysEnabled = relaysEnabled,
        relayReconnectIntervalM = relayReconnectIntervalM,
        startBrowser = startBrowser,
        natEnabled = natEnabled,
        natLeaseMinutes = natLeaseMinutes,
        natRenewalMinutes = natRenewalMinutes,
        natTimeoutSeconds = natTimeoutSeconds,
        urAccepted = urAccepted,
        urSeen = urSeen,
        urUniqueId = urUniqueId.orEmpty(),
        urURL = urURL.orEmpty().ifEmpty { "https://data.syncthing.net/newdata" },
        urInitialDelayS = urInitialDelayS,
        autoUpgradeIntervalH = autoUpgradeIntervalH,
        upgradeToPreReleases = upgradeToPreReleases,
        keepTemporariesH = keepTemporariesH,
        progressUpdateIntervalS = progressUpdateIntervalS,
        limitBandwidthInLan = limitBandwidthInLan,
        minHomeDiskFree = minHomeDiskFree?.toDto() ?: MinDiskFreeDto(),
        releasesURL = releasesURL.orEmpty().ifEmpty { "https://upgrades.syncthing.net/meta.json" },
        alwaysLocalNets = alwaysLocalNets?.filterNotNull().orEmpty(),
        overwriteRemoteDeviceNamesOnConnect = overwriteRemoteDeviceNamesOnConnect,
        tempIndexMinBlocks = tempIndexMinBlocks,
        unackedNotificationIDs = unackedNotificationIDs?.filterNotNull().orEmpty(),
        trafficClass = trafficClass,
        setLowPriority = setLowPriority,
        maxFolderConcurrency = maxFolderConcurrency,
        crURL = crURL.orEmpty().ifEmpty { "https://crash.syncthing.net/newcrash" },
        crashReportingEnabled = crashReportingEnabled,
        stunKeepaliveStartS = stunKeepaliveStartS,
        stunKeepaliveMinS = stunKeepaliveMinS,
        stunServers = stunServers?.filterNotNull().orEmpty().ifEmpty { listOf("default") },
        maxConcurrentIncomingRequestKiB = maxConcurrentIncomingRequestKiB,
        announceLANAddresses = announceLANAddresses,
        sendFullIndexOnUpgrade = sendFullIndexOnUpgrade,
        featureFlags = featureFlags?.filterNotNull().orEmpty(),
        auditEnabled = auditEnabled,
        auditFile = auditFile.orEmpty(),
        connectionLimitEnough = connectionLimitEnough,
        connectionLimitMax = connectionLimitMax,
        connectionPriorityTcpLan = connectionPriorityTcpLan,
        connectionPriorityQuicLan = connectionPriorityQuicLan,
        connectionPriorityTcpWan = connectionPriorityTcpWan,
        connectionPriorityQuicWan = connectionPriorityQuicWan,
        connectionPriorityRelay = connectionPriorityRelay,
        connectionPriorityUpgradeThreshold = connectionPriorityUpgradeThreshold,
    )

private fun Options.MinHomeDiskFree.toDto(): MinDiskFreeDto =
    MinDiskFreeDto(
        value = value.toString().toDouble(),
        unit = unit.orEmpty().ifEmpty { "%" },
    )
