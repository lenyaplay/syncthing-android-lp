package com.nutomic.syncthingandroid.http.retrofit.data.remote

import androidx.core.util.Consumer
import com.nutomic.syncthingandroid.ApplicationScope
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderStatusDto
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PendingFoldersDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

@Singleton
class SyncthingApiBridge @Inject constructor(@ApplicationScope private val scope: CoroutineScope) {
    fun getFolderStatus(
        folderId: String,
        dbApi: SyncthingDbApi,
        onSuccess: (FolderStatusDto) -> Unit,
        onError: (Exception) -> Unit
    ): Unit {
        scope.launch {
            try {
                withContext(Dispatchers.Main) {
                    onSuccess(dbApi.getFolderStatus(folderId))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onError(e)
                }
            }
        }
    }

    fun getFolder(
        folderId: String,
        dbApi: SyncthingConfigApi,
        onSuccess: (FolderConfigDto) -> Unit,
        onError: (Exception) -> Unit,
    ): Unit {
        scope.launch {
            try {
                withContext(Dispatchers.Main) {
                    onSuccess(dbApi.getFolder(folderId))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onError(e)
                }
            }
        }
    }

    fun getFolderStatusWithConfig(
        folderId: String,
        dbApi: SyncthingDbApi,
        configApi: SyncthingConfigApi,
        onSuccess: (FolderStatusDto, FolderConfigDto) -> Unit,
        onError: (Exception) -> Unit
    ) {
        scope.launch {
            try {
                val statusDeferred = async { dbApi.getFolderStatus(folderId) }
                val configDeferred = async { configApi.getFolder(folderId) }

                val status = statusDeferred.await()
                val config = configDeferred.await()

                withContext(Dispatchers.Main) {
                    onSuccess(status, config)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onError(e)
                }
            }
        }
    }

    fun getPendingFolders(
        deviceId: String? = null,
        clusterApi: SyncthingClusterApi,
        onSuccess: (PendingFoldersDto) -> Unit,
        onError: (Exception) -> Unit
    ) {
        scope.launch {
            try {
                withContext(Dispatchers.Main) {
                    onSuccess(clusterApi.getPendingFolders(deviceId))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onError(e)
                }
            }
        }
    }

    fun folderStatusToJson(dto: FolderStatusDto): String {
        return Json.encodeToString(dto)
    }
}