package com.nutomic.syncthingandroid.activities

import android.content.ContentResolver
import android.net.Uri
import android.text.TextUtils
import android.util.Log
import android.webkit.MimeTypeMap
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ShareActivityBugRegressionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.e(any(), any()) } returns 0
        every { Log.e(any(), any(), any()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        mockkStatic(MimeTypeMap::class)
        every { MimeTypeMap.getSingleton() } returns mockk(relaxed = true)
        mockkStatic(TextUtils::class)
        every { TextUtils.isEmpty(any()) } answers { firstArg<CharSequence?>().isNullOrEmpty() }
    }

    @After
    fun tearDown() {
        unmockkStatic(Log::class)
        unmockkStatic(MimeTypeMap::class)
        unmockkStatic(TextUtils::class)
    }

    /** Item #5: content:// URI with null DISPLAY_NAME and null lastPathSegment must return null without NPE. */
    @Test
    fun getDisplayNameForUri_contentUriWithNullLastPathSegment_returnsNullWithoutNpe() {
        val resolver = mockk<ContentResolver> {
            every { getType(any()) } returns null
        }
        val activity = mockk<ShareActivity>(relaxed = true) {
            every { contentResolver } returns resolver
            every { getDisplayNameForUri(any()) } answers { callOriginal() }
        }
        val uri = mockk<Uri> {
            every { scheme } returns ContentResolver.SCHEME_CONTENT
            every { lastPathSegment } returns null
        }

        val name = activity.getDisplayNameForUri(uri)

        assertThat(name).isNull()
    }

    /** Review bug #3/#4: invalid names (".", "..", whitespace) and getType() SecurityException must return null without appending extension or crashing. */
    @Test
    fun getDisplayNameForUri_dotOrWhitespaceOrProviderSecurityException_doesNotAppendExtensionOrCrash() {
        val mimeMap = mockk<MimeTypeMap>(relaxed = true) {
            every { getExtensionFromMimeType("image/jpeg") } returns "jpg"
        }
        every { MimeTypeMap.getSingleton() } returns mimeMap

        val resolver = mockk<ContentResolver> {
            every { getType(any()) } returns "image/jpeg"
            every { query(any(), any(), any(), any(), any()) } returns null
        }
        val activity = mockk<ShareActivity>(relaxed = true) {
            every { contentResolver } returns resolver
            every { getDisplayNameForUri(any()) } answers { callOriginal() }
            every { this@mockk["getDisplayNameFromContentResolver"](any<Uri>()) } answers { callOriginal() }
            every { this@mockk["safeGetMimeType"](any<Uri>()) } answers { callOriginal() }
        }
        listOf(".", "..", "   ").forEach { badSegment ->
            val uri = mockk<Uri> {
                every { scheme } returns ContentResolver.SCHEME_CONTENT
                every { lastPathSegment } returns badSegment
            }
            assertThat(activity.getDisplayNameForUri(uri)).isNull()
        }

        val throwingResolver = mockk<ContentResolver> {
            every { getType(any()) } throws SecurityException("denied")
        }
        val throwingActivity = mockk<ShareActivity>(relaxed = true) {
            every { contentResolver } returns throwingResolver
            every { getDisplayNameForUri(any()) } answers { callOriginal() }
            every { this@mockk["getDisplayNameFromContentResolver"](any<Uri>()) } answers { callOriginal() }
            every { this@mockk["safeGetMimeType"](any<Uri>()) } answers { callOriginal() }
        }
        val validUri = mockk<Uri> {
            every { scheme } returns ContentResolver.SCHEME_CONTENT
            every { lastPathSegment } returns "photo"
        }
        assertThat(throwingActivity.getDisplayNameForUri(validUri)).isEqualTo("photo")
    }

    /** Item #5: sanitizeDisplayName must reject traversal / empty names so CopyFilesTask never targets a directory. */
    @Test
    fun sanitizeDisplayName_rejectsTraversalAndNormalizesSeparators() {
        assertThat(ShareActivity.sanitizeDisplayName(null)).isNull()
        assertThat(ShareActivity.sanitizeDisplayName("")).isNull()
        assertThat(ShareActivity.sanitizeDisplayName(".")).isNull()
        assertThat(ShareActivity.sanitizeDisplayName("..")).isNull()
        assertThat(ShareActivity.sanitizeDisplayName("a/b\\c.txt")).isEqualTo("a-b-c.txt")
    }

    /** Item #5: CopyFilesTask must report error instead of crashing when openInputStream returns null or throws SecurityException. */
    @Test
    fun copyFilesTask_nullInputStreamAndSecurityException_returnsErrorWithoutCrashing() {
        val nullStreamUri = mockk<Uri>()
        val deniedUri = mockk<Uri>()
        val outDir = tempFolder.newFolder("dest")
        val folder = FolderConfigDto(id = "f1", label = "Docs", path = outDir.absolutePath)

        val resolver = mockk<ContentResolver> {
            every { openInputStream(nullStreamUri) } returns null
            every { openInputStream(deniedUri) } throws SecurityException("no permission")
        }
        val activity = mockk<ShareActivity>(relaxed = true) {
            every { isFinishing } returns false
            every { contentResolver } returns resolver
        }

        val nullStreamTask = ShareActivity.CopyFilesTask(
            activity,
            mapOf(nullStreamUri to "missing.txt"),
            folder,
            outDir,
            false,
        )
        assertThat(nullStreamTask.doInBackground()).isTrue()
        assertThat(File(outDir, "missing.txt").exists()).isFalse()

        val securityTask = ShareActivity.CopyFilesTask(
            activity,
            mapOf(deniedUri to "denied.txt"),
            folder,
            outDir,
            false,
        )
        assertThat(securityTask.doInBackground()).isTrue()
        assertThat(File(outDir, "denied.txt").exists()).isFalse()
    }
}
