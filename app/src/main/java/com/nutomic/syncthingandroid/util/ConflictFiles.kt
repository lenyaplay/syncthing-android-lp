package com.nutomic.syncthingandroid.util

import com.nutomic.syncthingandroid.model.Folder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

private val CONFLICT_NAME_REGEX =
    Regex("""^.+\.sync-conflict-\d{8}-\d{6}-[A-Z0-9]{7}(\.[^/]+)?$""")

suspend fun findConflictFiles(folder: Folder): List<String> = withContext(Dispatchers.IO) {
    val folderPath = folder.path
    if (folderPath.isNullOrBlank()) return@withContext emptyList()

    val folderRoot = File(folderPath).normalize()
    if (!folderRoot.isDirectory) return@withContext emptyList()

    val skipDirs = setOf(
        resolveMarkerDir(folderRoot, folder),
        resolveVersionsDir(folderRoot, folder),
    )

    val result = mutableListOf<String>()

    folderRoot.walkTopDown()
        .onEnter { dir ->
            coroutineContext.ensureActive()
            dir == folderRoot || dir.normalize() !in skipDirs
        }
        .forEach { file ->
            coroutineContext.ensureActive()
            if (file.isFile && isConflictFile(file.name)) {
                result += file.relativeTo(folderRoot).invariantSeparatorsPath
            }
        }

    result
}

private fun resolveMarkerDir(folderRoot: File, folder: Folder): File {
    val markerName = folder.markerName
    val resolvedName = if (!markerName.isNullOrBlank()) markerName else ".stfolder"
    return folderRoot.resolve(resolvedName).normalize()
}

private fun resolveVersionsDir(folderRoot: File, folder: Folder): File {
    val versioning = folder.versioning
    val fsPath = versioning?.fsPath
    val legacyPath = versioning?.params?.get("versionsPath")

    val versionsPath = when {
        !fsPath.isNullOrBlank() -> fsPath
        !legacyPath.isNullOrBlank() -> legacyPath
        else -> ".stversions"
    }

    return folderRoot.resolve(versionsPath).normalize()
}
private fun isConflictFile(name: String): Boolean {
    val isTempFile = name.startsWith(".syncthing.") && name.endsWith(".tmp")
    return !isTempFile && ".sync-conflict-" in name && CONFLICT_NAME_REGEX.matches(name)
}