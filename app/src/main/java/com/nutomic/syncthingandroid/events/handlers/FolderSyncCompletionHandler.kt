package com.nutomic.syncthingandroid.events.handlers

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.util.Log
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.FolderCompletionOutcome
import com.nutomic.syncthingandroid.http.retrofit.SyncStatusRepository
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.util.ConflictFilesFinder
import com.nutomic.syncthingandroid.util.Util
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runs post-completion side effects (conflict file scan, optional folder script hook, and
 * third-party sync-complete broadcast) off the event poll loop and scoped to the active `Online`
 * session.
 *
 * Session changes are reconciled synchronously under [lock] inside [onCompletion] so a delayed
 * `connectionState` collector can never cancel jobs that belong to a newer `Online` session.
 */
@Singleton
class FolderSyncCompletionHandler(
    private val context: Context,
    private val preferences: SharedPreferences,
    private val clientHolder: SyncthingClientHolder,
    private val syncStatusRepository: SyncStatusRepository,
    private val conflictFilesFinder: ConflictFilesFinder,
    private val appScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    observeState: Boolean = true,
) {
    private val lock = Any()
    private val activeConflictJobs = HashMap<String, Job>()
    private val activeCompletionJobs = HashMap<String, Job>()
    private var lastOnline: SyncthingConnectionState.Online? = null

    @Inject
    constructor(
        context: Context,
        preferences: SharedPreferences,
        clientHolder: SyncthingClientHolder,
        syncStatusRepository: SyncStatusRepository,
        conflictFilesFinder: ConflictFilesFinder,
        @ApplicationScope appScope: CoroutineScope,
    ) : this(
        context = context,
        preferences = preferences,
        clientHolder = clientHolder,
        syncStatusRepository = syncStatusRepository,
        conflictFilesFinder = conflictFilesFinder,
        appScope = appScope,
        ioDispatcher = Dispatchers.IO,
        observeState = true,
    )

    init {
        if (observeState) {
            appScope.launch {
                clientHolder.connectionState.collect {
                    val toCancel = synchronized(lock) { reconcileSessionLocked().second }
                    toCancel.forEach { it.cancel() }
                }
            }
        }
    }

    /**
     * Reconciles [lastOnline] with [SyncthingClientHolder.connectionState] under [lock].
     * Returns the current `Online` session (if any) and any stale jobs to cancel outside [lock].
     */
    private fun reconcileSessionLocked(): Pair<SyncthingConnectionState.Online?, List<Job>> {
        val current = clientHolder.connectionState.value
        val nextOnline = current as? SyncthingConnectionState.Online
        if (nextOnline !== lastOnline) {
            val staleJobs = drainActiveJobsLocked()
            lastOnline = nextOnline
            return nextOnline to staleJobs
        }
        return nextOnline to emptyList()
    }

    private fun drainActiveJobsLocked(): List<Job> {
        val jobs = ArrayList<Job>(activeConflictJobs.size + activeCompletionJobs.size)
        jobs.addAll(activeConflictJobs.values)
        jobs.addAll(activeCompletionJobs.values)
        activeConflictJobs.clear()
        activeCompletionJobs.clear()
        return jobs
    }

    fun onCompletion(outcome: FolderCompletionOutcome) {
        val (session, staleJobs) = synchronized(lock) { reconcileSessionLocked() }
        staleJobs.forEach { it.cancel() }
        if (session == null) {
            return
        }

        val folderKey = outcome.folder.id.ifEmpty { outcome.folder.path }

        if (outcome.shouldFindConflictFiles) {
            val job =
                conflictFilesFinder.findAsync(outcome.folder) { conflictFiles ->
                    if (clientHolder.connectionState.value === session) {
                        syncStatusRepository.setDiscoveredConflictFiles(
                            outcome.folder.id,
                            conflictFiles,
                        )
                    }
                }
            val replaced =
                registerJob(activeConflictJobs, folderKey, session, job)
            replaced?.cancel()
            job.invokeOnCompletion {
                synchronized(lock) {
                    if (activeConflictJobs[folderKey] === job) {
                        activeConflictJobs.remove(folderKey)
                    }
                }
            }
        }

        if (outcome.shouldNotifySyncCompleted) {
            val job =
                appScope.launch(ioDispatcher) {
                    try {
                        if (clientHolder.connectionState.value !== session) {
                            return@launch
                        }
                        executeSyncCompleted(outcome)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(
                            TAG,
                            "Failed post-completion hook for folder=${outcome.folder.id}",
                            e,
                        )
                    }
                }
            val replaced =
                registerJob(activeCompletionJobs, folderKey, session, job)
            replaced?.cancel()
            job.invokeOnCompletion {
                synchronized(lock) {
                    if (activeCompletionJobs[folderKey] === job) {
                        activeCompletionJobs.remove(folderKey)
                    }
                }
            }
        }
    }

    private fun registerJob(
        map: HashMap<String, Job>,
        key: String,
        session: SyncthingConnectionState.Online,
        job: Job,
    ): Job? {
        val shouldCancelImmediately: Boolean
        val previous: Job?
        synchronized(lock) {
            if (lastOnline !== session || clientHolder.connectionState.value !== session) {
                shouldCancelImmediately = true
                previous = null
            } else {
                shouldCancelImmediately = false
                previous = map.put(key, job)
            }
        }
        if (shouldCancelImmediately) {
            job.cancel()
        }
        return previous
    }

    private fun executeSyncCompleted(outcome: FolderCompletionOutcome) {
        val folder = outcome.folder
        Log.d(TAG, "Folder sync completed: folder=[${folder.id}]")

        val runScriptEnabled =
            preferences.getBoolean(Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(folder.id), false)
        if (runScriptEnabled) {
            Util.runScriptSet(
                folder.path + "/" + Constants.FILENAME_STFOLDER,
                arrayOf("sync_complete"),
            )
        }

        val intent =
            Intent().apply {
                action = ACTION_NOTIFY_FOLDER_SYNC_COMPLETE
                putExtra("deviceId", outcome.deviceId)
                putExtra("folderId", folder.id)
                putExtra("folderLabel", folder.label)
                putExtra("folderPath", folder.path)
                putExtra("folderState", outcome.folderState)
            }
        val appContext = context.applicationContext
        for (packageId in SUBSCRIBER_PACKAGES) {
            intent.setPackage(packageId)
            appContext.sendBroadcast(intent, PERMISSION_RECEIVE_SYNC_STATUS)
        }
    }

    fun cancelActiveWork() {
        val toCancel =
            synchronized(lock) {
                lastOnline = null
                drainActiveJobsLocked()
            }
        toCancel.forEach { it.cancel() }
    }

    companion object {
        private const val TAG = "FolderSyncCompletion"
        internal const val ACTION_NOTIFY_FOLDER_SYNC_COMPLETE =
            ".ACTION_NOTIFY_FOLDER_SYNC_COMPLETE"
        internal const val PERMISSION_RECEIVE_SYNC_STATUS = ".permission.RECEIVE_SYNC_STATUS"
        private val SUBSCRIBER_PACKAGES = listOf("org.decsync.cc")
    }
}
