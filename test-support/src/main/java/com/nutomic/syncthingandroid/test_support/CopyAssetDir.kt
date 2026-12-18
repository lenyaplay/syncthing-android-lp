package com.nutomic.syncthingandroid.test_support

import android.content.Context
import java.io.File
import kotlin.collections.orEmpty

fun Context.copyAssetDir(assetPath: String, targetDir: File) {
    targetDir.mkdirs()
    val entries = assets.list(assetPath).orEmpty()
    for (name in entries) {
        assets.open("$assetPath/$name").use { input ->
            File(targetDir, name).outputStream().use { output ->
                input.copyTo(output)
            }
        }
    }
}