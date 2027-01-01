package com.nutomic.syncthingandroid.http.retrofit

import android.content.SharedPreferences
import android.util.Log
import androidx.core.util.Consumer
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SystemStatusDto
import com.nutomic.syncthingandroid.http.retrofit.data.remote.SyncthingSystemApi
import com.nutomic.syncthingandroid.service.Constants
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Facade over Retrofit system and DB action endpoints that replaces the remaining command/query
 * methods of legacy `RestApi` / Volley.
 */
@Singleton
class SystemRepository(
    private val clientHolder: SyncthingClientHolder,
    private val appScope: CoroutineScope,
    private val preferences: SharedPreferences,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    @Inject
    constructor(
        clientHolder: SyncthingClientHolder,
        @ApplicationScope appScope: CoroutineScope,
        preferences: SharedPreferences,
    ) : this(
        clientHolder = clientHolder,
        appScope = appScope,
        preferences = preferences,
        ioDispatcher = Dispatchers.IO,
    )

    suspend fun getSystemStatus(): Result<SystemStatusDto> {
        val session =
            clientHolder.onlineOrNull
                ?: return Result.failure(IllegalStateException("Syncthing is not online"))
        return try {
            Result.success(session.systemApi.getStatus())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "getSystemStatus failed", e)
            Result.failure(e)
        }
    }

    fun getSystemStatusAsync(onResult: Consumer<SystemStatusDto>) {
        val session = clientHolder.onlineOrNull ?: return
        appScope.launch {
            try {
                val status = session.systemApi.getStatus()
                if (clientHolder.onlineOrNull !== session) {
                    return@launch
                }
                withContext(Dispatchers.Main.immediate) {
                    if (clientHolder.onlineOrNull === session) {
                        onResult.accept(status)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "getSystemStatusAsync failed", e)
            }
        }
    }

    /**
     * Streams `/rest/debug/support` directly to a temporary file on [ioDispatcher] and moves it
     * into [targetFile] only after the stream completes cleanly. Always returns `true` or `false`
     * without leaving callers hanging on errors.
     */
    suspend fun downloadSupportBundle(targetFile: File): Boolean {
        val session = clientHolder.onlineOrNull ?: return false
        return withContext(ioDispatcher) {
            val parent = targetFile.parentFile
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                Log.w(TAG, "downloadSupportBundle: failed to create dir ${parent.path}")
                return@withContext false
            }
            val tempFile = File.createTempFile("${targetFile.name}.", ".tmp", parent)
            try {
                session.systemApi.getSupportBundle().use { body ->
                    body.byteStream().use { input ->
                        FileOutputStream(tempFile).use { output ->
                            input.copyTo(output)
                            output.flush()
                        }
                    }
                }
                if (tempFile.renameTo(targetFile)) {
                    true
                } else {
                    if (targetFile.exists() && !targetFile.delete()) {
                        Log.w(TAG, "downloadSupportBundle: failed to replace ${targetFile.path}")
                        tempFile.delete()
                        false
                    } else if (tempFile.renameTo(targetFile)) {
                        true
                    } else {
                        Log.w(TAG, "downloadSupportBundle: failed to move ${tempFile.path}")
                        tempFile.delete()
                        false
                    }
                }
            } catch (e: CancellationException) {
                tempFile.delete()
                throw e
            } catch (e: IOException) {
                tempFile.delete()
                Log.w(TAG, "downloadSupportBundle: IO failure for ${targetFile.path}", e)
                false
            } catch (e: Exception) {
                tempFile.delete()
                Log.w(TAG, "downloadSupportBundle: failed for ${targetFile.path}", e)
                false
            }
        }
    }

    fun overrideFolderAsync(folderId: String?) {
        if (folderId.isNullOrBlank()) {
            return
        }
        val session = clientHolder.onlineOrNull ?: return
        Log.d(TAG, "overrideFolderAsync '$folderId'")
        appScope.launch {
            try {
                session.dbApi.overrideFolder(folderId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "overrideFolderAsync failed for '$folderId'", e)
            }
        }
    }

    fun revertFolderAsync(folderId: String?) {
        if (folderId.isNullOrBlank()) {
            return
        }
        val session = clientHolder.onlineOrNull ?: return
        Log.d(TAG, "revertFolderAsync '$folderId'")
        appScope.launch {
            try {
                session.dbApi.revertFolder(folderId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "revertFolderAsync failed for '$folderId'", e)
            }
        }
    }

    fun scanAllAsync() {
        val session = clientHolder.onlineOrNull ?: return
        Log.d(TAG, "scanAllAsync")
        appScope.launch {
            try {
                session.dbApi.scanAll()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "scanAllAsync failed", e)
            }
        }
    }

    /**
     * Queries available debug facilities once per Syncthing native binary version and persists
     * them in [SharedPreferences].
     */
    suspend fun updateDebugFacilitiesIfNeeded(
        systemApi: SyncthingSystemApi,
        version: String,
    ) {
        if (version.isEmpty()) {
            return
        }
        val lastBinaryVersion = preferences.getString(Constants.PREF_LAST_BINARY_VERSION, "")
        if (version == lastBinaryVersion) {
            return
        }
        try {
            val logLevels = systemApi.getLogLevels()
            val facilities = logLevels.packages.keys
            val editor = preferences.edit()
            if (facilities.isNotEmpty()) {
                editor.putStringSet(Constants.PREF_DEBUG_FACILITIES_AVAILABLE, HashSet(facilities))
            }
            editor.putString(Constants.PREF_LAST_BINARY_VERSION, version).apply()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "updateDebugFacilitiesIfNeeded: failed to fetch log levels", e)
        }
    }

    companion object {
        private const val TAG = "SystemRepository"
    }
}
