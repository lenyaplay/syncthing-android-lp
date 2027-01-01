package com.nutomic.syncthingandroid.http.retrofit.data.dto

import kotlinx.serialization.Serializable

@Serializable
data class OptionsConfigDto(
    val listenAddresses: List<String> = listOf("default"),
    val globalAnnounceServers: List<String> = listOf("default"),
    val globalAnnounceEnabled: Boolean = true,
    val localAnnounceEnabled: Boolean = true,
    val localAnnouncePort: Int = 21027,
    val localAnnounceMCAddr: String = "[ff12::8384]:21027",
    val maxSendKbps: Int = 0,
    val maxRecvKbps: Int = 0,
    val reconnectionIntervalS: Int = 20,
    val relaysEnabled: Boolean = true,
    val relayReconnectIntervalM: Int = 10,
    val startBrowser: Boolean = false,
    val natEnabled: Boolean = true,
    val natLeaseMinutes: Int = 60,
    val natRenewalMinutes: Int = 30,
    val natTimeoutSeconds: Int = 10,
    val urAccepted: Int = 0,
    val urSeen: Int = 0,
    val urUniqueId: String = "",
    val urURL: String = "https://data.syncthing.net/newdata",
    val urInitialDelayS: Int = 1800,
    val autoUpgradeIntervalH: Int = 0,
    val upgradeToPreReleases: Boolean = false,
    val keepTemporariesH: Int = 24,
    val progressUpdateIntervalS: Int = 5,
    val limitBandwidthInLan: Boolean = false,
    val minHomeDiskFree: MinDiskFreeDto = MinDiskFreeDto(),
    val releasesURL: String = "https://upgrades.syncthing.net/meta.json",
    val alwaysLocalNets: List<String> = emptyList(),
    val overwriteRemoteDeviceNamesOnConnect: Boolean = false,
    val tempIndexMinBlocks: Int = 10,
    val unackedNotificationIDs: List<String> = emptyList(),
    val trafficClass: Int = 0,
    val setLowPriority: Boolean = true,
    val maxFolderConcurrency: Int = 0,
    val crURL: String = "https://crash.syncthing.net/newcrash",
    val crashReportingEnabled: Boolean = true,
    val stunKeepaliveStartS: Int = 180,
    val stunKeepaliveMinS: Int = 20,
    val stunServers: List<String> = listOf("default"),
    val maxConcurrentIncomingRequestKiB: Int = 0,
    val announceLANAddresses: Boolean = true,
    val sendFullIndexOnUpgrade: Boolean = false,
    val featureFlags: List<String> = emptyList(),
    val auditEnabled: Boolean = false,
    val auditFile: String = "",
    val connectionLimitEnough: Int = 0,
    val connectionLimitMax: Int = 0,
    val connectionPriorityTcpLan: Int = 10,
    val connectionPriorityQuicLan: Int = 20,
    val connectionPriorityTcpWan: Int = 30,
    val connectionPriorityQuicWan: Int = 40,
    val connectionPriorityRelay: Int = 50,
    val connectionPriorityUpgradeThreshold: Int = 0,
) {
    companion object {
        @JvmField val DEFAULT = OptionsConfigDto()
        const val USAGE_REPORTING_UNDECIDED = 0
        const val USAGE_REPORTING_DENIED = -1
        const val DEFAULT_UR_VERSION_MAX = 3
    }

    fun resolveUrVersionMax(urVersionMax: Int?): Int =
        urVersionMax ?: urSeen.takeIf { it > 0 } ?: DEFAULT_UR_VERSION_MAX

    fun isUsageReportingAccepted(urVersionMax: Int?): Boolean =
        urAccepted >= resolveUrVersionMax(urVersionMax)

    fun isUsageReportingDecided(urVersionMax: Int?): Boolean =
        isUsageReportingAccepted(urVersionMax) || urAccepted == USAGE_REPORTING_DENIED
}
