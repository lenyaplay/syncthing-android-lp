package com.nutomic.syncthingandroid.test_support

import android.annotation.SuppressLint
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import java.io.File

@SuppressLint("DiscouragedApi")
object FileLogger {
    /**
     * Logs the directory and file tree for the specified [dir] to Logcat.
     *
     * Intended for directories directly accessible to the shell user (UI Automator) without
     * switching package context—such as external storage (`/storage/emulated/0/...`), temporary
     * folders (`/data/local/tmp`), or directories owned by the test process itself.
     *
     * The header prints the full absolute path, while each entry is formatted relative to
     * the parent of [dir].
     *
     * Usage example:
     * ```kotlin
     * FileLogger.logFileTree(testCacheDir)
     * ```
     *
     * Sample Logcat output:
     * ```text
     * === TREE FOR /storage/emulated/0/Android/data/com.nutomic.syncthingandroid.e2e/cache ===
     * cache
     * cache/cert.pem
     * cache/config.xml
     * cache/key.pem
     * ```
     *
     * @param dir The target directory whose contents will be logged.
     */
    fun logFileTree(dir: File) {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val path = dir.absolutePath
        val parentPrefix = dir.parentFile?.absolutePath?.plus("/") ?: ""
        val output = device.executeShellCommand("find $path")

        Log.d(TAG, "=== TREE FOR $path ===")
        output.lines()
            .filter { it.isNotBlank() }
            .forEach { line ->
                Log.d(TAG, line.removePrefix(parentPrefix))
            }
    }

    /**
     * Logs the directory and file tree inside an app's private internal storage using `run-as`.
     *
     * Intended for inspecting internal directories of a target package (`/data/user/<userId>/<packageName>/...`)
     * that are otherwise restricted from direct access by the instrumentation test process.
     *
     * **Requirement:** The target application must be built with `android:debuggable="true"`.
     *
     * Usage examples:
     * ```kotlin
     * // Log contents of the files/ directory
     * FileLogger.logFileTreeWithRunAs(packageName, "files")
     *
     * // Log all private app directories (files, shared_prefs, databases, cache)
     * FileLogger.logFileTreeWithRunAs(packageName, ".")
     * ```
     *
     * Sample Logcat output:
     * ```text
     * === TREE FOR /data/user/0/com.github.catfriend1.syncthingfork.autotest/files ===
     * files
     * files/cert.pem
     * files/config.xml
     * files/key.pem
     * ```
     *
     * @param packageName The package name of the target application (e.g., `"com.github.catfriend1.syncthingfork.autotest"`).
     * @param relativePath The path relative to the app's root data directory (e.g., `"files"`, `"shared_prefs"`, or `"."`).
     */
    fun logFileTreeWithRunAs(packageName: String, relativePath: String) {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val targetPath = relativePath.trimStart('/').ifEmpty { "." }
        val output = device.executeShellCommand("run-as $packageName find $targetPath")

        val baseDir = device.executeShellCommand("run-as $packageName pwd").trim()
        val fullPath = if (targetPath == ".") baseDir else "$baseDir/$targetPath"
        Log.d(TAG, "=== TREE FOR $fullPath ===")
        output.lines()
            .filter { it.isNotBlank() }
            .forEach { line ->
                Log.d(TAG, line)
            }
    }

    const val TAG = "FileLogger"
}