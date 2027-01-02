package com.nutomic.syncthingandroid.util

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import io.mockk.verify
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileUtilsOpenBugRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.v(any(), any()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any()) } returns 0
        every { Log.e(any(), any(), any()) } returns 0

        mockkStatic(Toast::class)
        every { Toast.makeText(any(), any<Int>(), any()) } returns mockk(relaxed = true)
        every { Toast.makeText(any(), any<CharSequence>(), any()) } returns mockk(relaxed = true)

        mockkStatic(FileProvider::class)
        mockkStatic(MimeTypeMap::class)
        every { MimeTypeMap.getSingleton() } returns mockk(relaxed = true)
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        unmockkStatic(Toast::class)
        unmockkStatic(FileProvider::class)
        unmockkStatic(MimeTypeMap::class)
        unmockkStatic(Intent::class)
        unmockkStatic(Uri::class)
        unmockkConstructor(Intent::class)
    }

    /** Item #9 (#363): getFileExtension must handle spaces, Cyrillic, reserved URL chars, uppercase, dotfiles, trailing dots, and parent dir dots. */
    @Test
    fun getFileExtension_handlesSpecialCharsAndEdgeCases() {
        assertThat(FileUtils.getFileExtension("/storage/emulated/0/Music/My Song.mp3")).isEqualTo("mp3")
        assertThat(FileUtils.getFileExtension("/storage/emulated/0/Docs/Отчёт (1) #2 %3.MP3")).isEqualTo("mp3")
        assertThat(FileUtils.getFileExtension("/storage/emulated/0/Docs/file?query.pdf")).isEqualTo("pdf")
        assertThat(FileUtils.getFileExtension("/storage/emulated/0/dir.v1/README")).isEqualTo("")
        assertThat(FileUtils.getFileExtension("/storage/emulated/0/Sync/.stignore")).isEqualTo("")
        assertThat(FileUtils.getFileExtension("/storage/emulated/0/Sync/file.")).isEqualTo("")
        assertThat(FileUtils.getFileExtension(null)).isEqualTo("")
        assertThat(FileUtils.getFileExtension("")).isEqualTo("")
    }

    /** Item #9: ActivityNotFoundException fallback in openFile must preserve the content:// FileProvider URI, use mime * / *, and keep read permission flag. */
    @Test
    fun openFile_whenNoDirectHandler_fallbackPreservesContentUriAndPermission() {
        val contentUri = mockk<Uri> { every { scheme } returns "content" }
        every { FileProvider.getUriForFile(any(), any(), any()) } returns contentUri

        val setDataCalls = mutableListOf<Pair<Uri?, String?>>()
        val flagsAdded = mutableListOf<Int>()
        mockkConstructor(Intent::class)
        every { anyConstructed<Intent>().setDataAndType(any(), any()) } answers {
            setDataCalls.add(firstArg<Uri?>() to secondArg<String?>())
            self as Intent
        }
        every { anyConstructed<Intent>().addFlags(any()) } answers {
            flagsAdded.add(firstArg())
            self as Intent
        }

        mockkStatic(Intent::class)
        val chooserIntent = mockk<Intent>(relaxed = true)
        every { Intent.createChooser(any(), any()) } returns chooserIntent

        var startCalls = 0
        val context = mockk<Context>(relaxed = true) {
            every { packageName } returns "com.example.test"
            every { getString(any()) } returns "Open with"
            every { startActivity(any()) } answers {
                startCalls++
                if (startCalls == 1) {
                    throw ActivityNotFoundException("no handler")
                }
            }
        }

        FileUtils.openFile(context, "/storage/emulated/0/Docs/Отчёт (1).mp3")

        assertThat(startCalls).isEqualTo(2)
        assertThat(setDataCalls).containsExactly(
            contentUri to "audio/mpeg",
            contentUri to "*/*",
        ).inOrder()
        assertThat(flagsAdded).containsExactly(
            Intent.FLAG_GRANT_READ_URI_PERMISSION,
            Intent.FLAG_GRANT_READ_URI_PERMISSION,
        )
        verify(exactly = 1) { context.startActivity(chooserIntent) }
    }

    /** Item #9: openFile must catch FileProvider IllegalArgumentException on unmapped paths instead of crashing. */
    @Test
    fun openFile_unmappedPath_showsToastAndDoesNotThrow() {
        every { FileProvider.getUriForFile(any(), any(), any()) } throws IllegalArgumentException("unmapped")
        val context = mockk<Context>(relaxed = true) {
            every { packageName } returns "com.example.test"
        }

        FileUtils.openFile(context, "/storage/ABCD-1234/unmapped/song.mp3")

        verify(exactly = 0) { context.startActivity(any()) }
        verify(exactly = 1) { Toast.makeText(context, any<Int>(), Toast.LENGTH_SHORT) }
    }

    /** Item #3: .apk files must open their parent folder in a file manager without requiring REQUEST_INSTALL_PACKAGES. */
    @Test
    fun openFile_apk_opensParentFolderAndHandlesMissingParent() {
        val parentDir = tempFolder.newFolder("apks")
        val apkPath = File(parentDir, "My App (1).APK").absolutePath

        mockkStatic(Uri::class)
        val folderUri = mockk<Uri>(relaxed = true)
        every { Uri.fromFile(parentDir) } returns folderUri

        val setDataCalls = mutableListOf<Pair<Uri?, String?>>()
        val extras = mutableListOf<Pair<String?, String?>>()
        mockkConstructor(Intent::class)
        every { anyConstructed<Intent>().setDataAndType(any(), any()) } answers {
            setDataCalls.add(firstArg<Uri?>() to secondArg<String?>())
            self as Intent
        }
        every { anyConstructed<Intent>().putExtra(any<String>(), any<String>()) } answers {
            extras.add(firstArg<String?>() to secondArg<String?>())
            self as Intent
        }
        every { anyConstructed<Intent>().addFlags(any()) } answers { self as Intent }

        val context = mockk<Context>(relaxed = true) {
            every { packageName } returns "com.example.test"
        }

        FileUtils.openFile(context, apkPath)

        verify(exactly = 0) { FileProvider.getUriForFile(any(), any(), any()) }
        verify(exactly = 1) { context.startActivity(any()) }
        assertThat(setDataCalls).containsExactly(folderUri to "resource/folder")
        assertThat(extras).containsExactly("org.openintents.extra.ABSOLUTE_PATH" to parentDir.absolutePath)

        FileUtils.openFile(context, "app.apk")

        verify(exactly = 1) { context.startActivity(any()) }
        verify(exactly = 1) { Toast.makeText(context, any<Int>(), Toast.LENGTH_SHORT) }
    }

    /** Item #9: openFolder must safely handle null/empty paths without throwing NPE. */
    @Test
    fun openFolder_nullOrEmptyPath_showsToastAndDoesNotThrow() {
        val context = mockk<Context>(relaxed = true) {
            every { getString(any(), any()) } returns "Invalid folder path"
        }

        FileUtils.openFolder(context, null)
        FileUtils.openFolder(context, "")

        verify(exactly = 0) { context.startActivity(any()) }
        verify(exactly = 2) { Toast.makeText(context, any<CharSequence>(), Toast.LENGTH_LONG) }
    }
}
