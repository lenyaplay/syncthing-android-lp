package com.nutomic.syncthingandroid.util

import android.util.Log
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException

private const val TAG = "ConflictFilesFinder"

class ConflictFilesFinder @Inject constructor(
    @ApplicationScope appScope: CoroutineScope,
) {
    private val scope = CoroutineScope(
        appScope.coroutineContext + SupervisorJob(appScope.coroutineContext[Job]),
    )
    private val activeJobs = ConcurrentHashMap<String, Job>()

    /**
     *  Called by RestApi/setRemoteCompletionInfo after folder completed.
     *  Check for ".sync-conflict-YYYYMMDD-HHMMSS-DEVICEI*" files.
     */
    fun findAsync(folder: FolderConfigDto, callback: (conflictFiles: List<String>) -> Unit): Job {
        val key = folder.id.ifEmpty { folder.path }
        activeJobs.remove(key)?.cancel()

        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                val files = findConflictFiles(folder)
                ensureActive()
                callback(files)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to scan conflicts for folder ${folder.id}", e)
                if (isActive) callback(emptyList())
            }
        }

        activeJobs[key] = job
        job.invokeOnCompletion { activeJobs.remove(key, job) }
        job.start()
        return job
    }

    fun close() {
        scope.cancel()
        activeJobs.clear()
    }
}