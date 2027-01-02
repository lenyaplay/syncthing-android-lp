package com.nutomic.syncthingandroid.recentchanges

import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.preference.PreferenceManager
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.activities.ThemedAppCompatActivity
import com.nutomic.syncthingandroid.http.retrofit.DeviceRepository
import com.nutomic.syncthingandroid.http.retrofit.DiskEventsRepository
import com.nutomic.syncthingandroid.http.retrofit.FolderRepository
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DiskEventDto
import com.nutomic.syncthingandroid.service.Constants.PREF_LOCAL_DEVICE_ID
import com.nutomic.syncthingandroid.service.Constants.PREF_SHOW_EXACT_TIMES
import com.nutomic.syncthingandroid.theme.ApplicationTheme
import com.nutomic.syncthingandroid.util.FileUtils
import javax.inject.Inject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Shows the list of recent changes to files and folders reported by the local Syncthing instance.
 */
class RecentChangesActivity : ThemedAppCompatActivity() {

    private var changes by mutableStateOf<List<RecentChange>>(emptyList())

    /** Drives the pull-to-refresh indicator; only set for refreshes the user asked for. */
    private var isRefreshing by mutableStateOf(false)

    /** Re-entrancy guard, separate from [isRefreshing] so background polls stay invisible. */
    private var refreshInFlight = false

    private var showExactTimes by mutableStateOf(false)
    private lateinit var preferences: SharedPreferences
    @Inject lateinit var deviceRepository: DeviceRepository
    @Inject lateinit var folderRepository: FolderRepository
    @Inject lateinit var diskEventsRepository: DiskEventsRepository
    @Inject lateinit var clientHolder: SyncthingClientHolder

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        (application as SyncthingApp).component().inject(this)
        enableEdgeToEdge()

        // Same store the Dagger-provided SharedPreferences wraps, read directly so this screen does
        // not need to be added to the injector for one boolean.
        preferences = PreferenceManager.getDefaultSharedPreferences(this)
        showExactTimes = preferences.getBoolean(PREF_SHOW_EXACT_TIMES, false)

        setContent {
            ApplicationTheme {
                RecentChangesScreen(
                    changes = changes,
                    isRefreshing = isRefreshing,
                    showExactTimes = showExactTimes,
                    onNavigateBack = { finish() },
                    onRefresh = { refresh() },
                    onToggleExactTimes = ::toggleExactTimes,
                    onItemClick = ::openChange,
                )
            }
        }

        startBackgroundPolling()
    }

    /**
     * Keeps the list current while the screen is in the foreground and Syncthing is online,
     * without ever showing the refresh indicator — new changes just appear.
     *
     * Uses short `timeout=1` Retrofit queries via [DiskEventsRepository] on a timer because
     * `/rest/events/disk` does not take a `since` parameter. `repeatOnLifecycle(STARTED)` stops
     * polling when the screen is not visible, and `collectLatest` cancels polling immediately on
     * leaving `Online`.
     */
    private fun startBackgroundPolling() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                clientHolder.connectionState.collectLatest { state ->
                    if (state !is SyncthingConnectionState.Online) {
                        return@collectLatest
                    }
                    refresh(showProgress = true)
                    while (true) {
                        delay(POLL_INTERVAL)
                        refresh(showProgress = false)
                    }
                }
            }
        }
    }

    /**
     * @param showProgress whether to drive the refresh indicator. False for background polls, so
     *   they update the list silently.
     */
    private fun refresh(showProgress: Boolean = true) {
        if (refreshInFlight) return
        if (clientHolder.onlineOrNull?.eventsApi == null) return

        refreshInFlight = true
        if (showProgress) isRefreshing = true
        // Scoped to the lifecycle, so a pending Retrofit request is cancelled if the screen goes away.
        lifecycleScope.launch {
            try {
                val devices =
                    deviceRepository.devices.value
                        ?: deviceRepository.getAllDevices().getOrNull()
                        ?: emptyList()
                val localDeviceId =
                    deviceRepository.getCachedLocalDevice()?.deviceID
                        ?: preferences.getString(PREF_LOCAL_DEVICE_ID, null)
                            ?.takeIf { it.isNotBlank() }
                        ?: deviceRepository.getLocalDeviceId().getOrNull().orEmpty()
                Log.v(TAG, "Querying disk events")
                diskEventsRepository.getDiskEvents(DISK_EVENT_LIMIT)
                    .onSuccess { diskEvents ->
                        changes = diskEvents
                            .toRecentChanges(devices, localDeviceId, getString(R.string.this_device))
                    }
                    .onFailure { error ->
                        Log.w(TAG, "Failed to fetch disk events", error)
                    }
            } finally {
                refreshInFlight = false
                isRefreshing = false
            }
        }
    }

    private fun openChange(change: RecentChange) {
        if (!change.canOpen) return
        Log.v(TAG, "User clicked item with title '${change.rawPath}'")
        val cached = folderRepository.getCachedFolderById(change.folderId)
        if (cached != null) {
            openChangeInFolder(change, cached.path)
            return
        }
        lifecycleScope.launch {
            val folder = folderRepository.getFolder(change.folderId).getOrNull()
            if (folder == null) {
                Log.e(TAG, "openChange: folder unavailable for id=[${change.folderId}]")
                return@launch
            }
            if (!isFinishing && !isDestroyed) {
                openChangeInFolder(change, folder.path)
            }
        }
    }

    private fun openChangeInFolder(change: RecentChange, folderPath: String) {
        val fullPath = folderPath + File.separator + change.rawPath
        when (change.type) {
            ChangeType.DIR -> FileUtils.openFolder(this, fullPath)
            ChangeType.FILE -> FileUtils.openFile(this, fullPath)
            ChangeType.UNKNOWN -> Log.e(TAG, "openChange: unknown type for path=[${change.rawPath}]")
        }
    }

    private fun toggleExactTimes() {
        showExactTimes = !showExactTimes
        preferences.edit { putBoolean(PREF_SHOW_EXACT_TIMES, showExactTimes) }
    }

    companion object {
        private const val TAG = "RecentChangesActivity"
        private const val DISK_EVENT_LIMIT = 100

        /** How often the foreground screen re-queries. Tune freely; each query is a local call. */
        private val POLL_INTERVAL = 5.seconds
    }
}

enum class ChangeType {
    FILE, DIR, UNKNOWN;

    companion object {
        fun of(raw: String?) = when (raw) {
            "file" -> FILE
            "dir" -> DIR
            else -> UNKNOWN
        }
    }
}

enum class ChangeAction {
    ADDED, DELETED, MODIFIED, UNKNOWN;

    companion object {
        fun of(raw: String?) = when (raw) {
            "added" -> ADDED
            "deleted" -> DELETED
            "modified" -> MODIFIED
            else -> UNKNOWN
        }
    }
}

/** Immutable UI model for a single row of [RecentChangesScreen]. */
@Immutable
data class RecentChange(
    val filename: String,
    val folderPath: String,
    val modifiedByName: String,
    /** Epoch millis of the change, or null if the reported timestamp could not be parsed. */
    val timeMillis: Long?,
    /** The timestamp exactly as Syncthing reported it; shown when [timeMillis] is null. */
    val rawTime: String,
    val type: ChangeType,
    val action: ChangeAction,
    /** Needed to resolve the on-disk location when the row is opened. */
    val folderId: String,
    val rawPath: String,
) {
    /** Deleted entries are gone from disk, and an unknown type has no viewer to launch. */
    val canOpen: Boolean get() = action != ChangeAction.DELETED && type != ChangeType.UNKNOWN
}

private fun List<DiskEventDto>.toRecentChanges(
    devices: List<DeviceConfigDto>,
    localDeviceId: String,
    thisDeviceLabel: String,
): List<RecentChange> {
    // Reused across the whole list rather than rebuilt per row. SimpleDateFormat is not thread-safe,
    // which is fine: this only ever runs on the main dispatcher.
    val timestampParser = SimpleDateFormat(RFC3339_PATTERN, Locale.US)
    return withoutUselessEvents().mapNotNull { event ->
        val data = event.data ?: return@mapNotNull null
        RecentChange(
            filename = fileNameOf(data.path),
            folderPath = "[${data.label}]${File.separator}${parentPathOf(data.path)}",
            modifiedByName = resolveDeviceName(data.modifiedBy, devices, localDeviceId, thisDeviceLabel),
            timeMillis = timestampParser.parseEpochMillisOrNull(event.time),
            rawTime = event.time,
            type = ChangeType.of(data.type),
            action = ChangeAction.of(data.action),
            folderId = data.folderID,
            rawPath = data.path,
        )
    }
}

private const val RFC3339_PATTERN = "yyyy-MM-dd'T'HH:mm:ssZ"

/**
 * Parses a Syncthing timestamp (RFC 3339, e.g. `2018-10-29T15:18:52.6183215+01:00`) to epoch millis,
 * or null if it does not parse.
 *
 * `SimpleDateFormat` is used rather than `java.time` because minSdk is 23 and core library desugaring
 * is not enabled, so `OffsetDateTime` would be unavailable on API 23–25. It needs the input normalised
 * first: the fractional seconds dropped (it cannot handle 7–9 digits), and the offset reduced from
 * `+01:00` to the RFC 822 `+0100` that the `Z` pattern expects.
 */
private fun SimpleDateFormat.parseEpochMillisOrNull(raw: String): Long? {
    if (raw.isEmpty()) return null
    val normalised = raw
        .replace(FRACTIONAL_SECONDS, "")
        .let { if (it.endsWith("Z")) it.dropLast(1) + "+0000" else it }
        .replace(OFFSET_WITH_COLON, "$1$2")
    return runCatching { parse(normalised)?.time }.getOrNull()
}

private val FRACTIONAL_SECONDS = Regex("\\.\\d+")
private val OFFSET_WITH_COLON = Regex("([+-]\\d{2}):(\\d{2})$")

/**
 * Drops disk events that are not useful to display:
 *  - events carrying no data,
 *  - an "added" entry whose exact path is deleted by a later event,
 *  - any entry inside a directory that a later event deletes.
 *
 * Later means "has a higher event id". Deletions are indexed up front so this stays linear in the
 * number of events (times path depth) instead of comparing every event against every other.
 *
 */
internal fun List<DiskEventDto>.withoutUselessEvents(): List<DiskEventDto> {
    val valid = filter { it.data != null }

    val lastDeletedAt = HashMap<String, Long>()
    val lastDirDeletedAt = HashMap<String, Long>()
    for (event in valid) {
        val data = event.data ?: continue
        if (ChangeAction.of(data.action) != ChangeAction.DELETED) continue
        lastDeletedAt.keepHighest(data.path, event.id)
        if (ChangeType.of(data.type) == ChangeType.DIR) {
            lastDirDeletedAt.keepHighest(data.path, event.id)
        }
    }
    if (lastDeletedAt.isEmpty()) return valid

    fun deletedAfter(map: Map<String, Long>, path: String, id: Long) = (map[path] ?: -1L) > id

    return valid.filterNot { event ->
        val data = event.data ?: return@filterNot true
        val path = data.path
        val supersededByDelete = ChangeAction.of(data.action) == ChangeAction.ADDED &&
            deletedAfter(lastDeletedAt, path, event.id)

        supersededByDelete ||
            path.ancestorPaths().any { deletedAfter(lastDirDeletedAt, it, event.id) }
    }
}

/**
 * Stores [value] under [key] unless a higher value is already recorded.
 *
 * Hand-rolled because the obvious alternatives — `merge`, `compute`, `putIfAbsent`, `getOrDefault` —
 * are all Java 8 default methods that require API 24, and minSdk is 23.
 */
private fun MutableMap<String, Long>.keepHighest(key: String, value: Long) {
    val current = this[key]
    if (current == null || value > current) {
        this[key] = value
    }
}

/** Ancestor directory paths, longest first: "a/b/c.txt" -> "a/b", "a". */
private fun String.ancestorPaths(): Sequence<String> = sequence {
    var slash = lastIndexOf('/')
    while (slash > 0) {
        yield(substring(0, slash))
        slash = lastIndexOf('/', slash - 1)
    }
}

/** Last path segment, e.g. "a/b/c.txt" -> "c.txt". */
private fun fileNameOf(path: String): String {
    // Encode "#" so Uri.parse handles it. See syncthing-android/651.
    val uriParseInput = path.replace("#", Uri.encode("#"))
    return uriParseInput.toUri().lastPathSegment.orEmpty()
}

/** Parent directory of a path, e.g. "a/b/c.txt" -> "a/b", "c.txt" -> "". */
private fun parentPathOf(path: String): String = path.substringBeforeLast('/', missingDelimiterValue = "")

/**
 * Resolves the partial device ID reported by Syncthing to a readable device name, or
 * [thisDeviceLabel] for the local device. Returns the input unchanged if it is blank or matches no
 * known device.
 */
private fun resolveDeviceName(
    modifiedBy: String,
    devices: List<DeviceConfigDto>,
    localDeviceId: String,
    thisDeviceLabel: String,
): String {
    if (modifiedBy.isEmpty()) return modifiedBy
    val device = devices.firstOrNull { it.deviceID.startsWith(modifiedBy) } ?: return modifiedBy
    return if (device.deviceID == localDeviceId) thisDeviceLabel else device.displayName
}
