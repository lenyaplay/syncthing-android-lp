package com.nutomic.syncthingandroid.service

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.os.Environment
import android.text.TextUtils
import android.util.Log
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.DaggerComponent
import com.nutomic.syncthingandroid.SyncthingApp
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.File
import java.util.HashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SyncthingRunnableStopBugRegressionTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private lateinit var app: SyncthingApp
    private lateinit var prefs: SharedPreferences
    private lateinit var notificationHandler: NotificationHandler

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.v(any(), any<String>()) } returns 0
        every { Log.d(any(), any<String>()) } returns 0
        every { Log.i(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>()) } returns 0
        every { Log.w(any(), any<String>(), any()) } returns 0
        every { Log.e(any(), any<String>()) } returns 0
        every { Log.e(any(), any<String>(), any()) } returns 0
        mockkStatic(Environment::class)
        every { Environment.getExternalStorageDirectory() } returns tempFolder.root
        mockkStatic(TextUtils::class)
        every { TextUtils.isEmpty(any()) } answers {
            val s = firstArg<CharSequence?>()
            s == null || s.isEmpty()
        }
        every { TextUtils.join(any<CharSequence>(), any<Iterable<*>>()) } answers {
            val delim = firstArg<CharSequence>()
            val items = secondArg<Iterable<*>>()
            items.joinToString(delim)
        }

        prefs = mockk(relaxed = true)
        every { prefs.getBoolean(any(), any()) } returns false
        every { prefs.getString(any(), any()) } returns ""
        notificationHandler = mockk(relaxed = true)

        val component = mockk<DaggerComponent>(relaxed = true)
        every { component.inject(any<SyncthingRunnable>()) } answers {
            val r = firstArg<SyncthingRunnable>()
            r.mPreferences = prefs
            r.mNotificationHandler = notificationHandler
        }

        app = mockk(relaxed = true)
        every { app.applicationContext } returns app
        every { app.component() } returns component
        every { app.filesDir } returns tempFolder.root
        every { app.cacheDir } returns tempFolder.root
        every { app.getExternalFilesDir(any()) } returns tempFolder.root
        every { app.getSystemService(Context.CONNECTIVITY_SERVICE) } returns
            mockk<ConnectivityManager>(relaxed = true)
        every { app.getString(any()) } returns "Syncthing-Fork"
        every { app.applicationInfo } returns
            android.content.pm.ApplicationInfo().apply {
                nativeLibraryDir = tempFolder.root.absolutePath
            }
    }

    @After
    fun tearDown() {
        unmockkStatic(TextUtils::class)
        unmockkStatic(Environment::class)
        unmockkStatic(Log::class)
    }

    @Test
    fun stopProcess_calledBeforeLaunchCompletes_destroysProcessAndSuppressesCrashNotification() {
        val processDestroyed = CountDownLatch(1)
        val launchEntered = CountDownLatch(1)
        val allowLaunchReturn = CountDownLatch(1)
        val process = mockk<Process>(relaxed = true)
        every { process.inputStream } returns ByteArrayInputStream(ByteArray(0))
        every { process.errorStream } returns ByteArrayInputStream(ByteArray(0))
        every { process.destroy() } answers { processDestroyed.countDown() }
        every { process.waitFor() } answers {
            processDestroyed.await(5, TimeUnit.SECONDS)
            143 // SIGTERM exit code
        }

        val runnable =
            object : SyncthingRunnable(app, Command.main) {
                override fun setupAndLaunch(env: HashMap<String, String>): Process {
                    launchEntered.countDown()
                    allowLaunchReturn.await(5, TimeUnit.SECONDS)
                    return process
                }
            }

        val t = Thread(runnable)
        t.start()
        assertThat(launchEntered.await(5, TimeUnit.SECONDS)).isTrue()

        // Request stop while setupAndLaunch is still executing (mProcess is still null).
        runnable.stopProcess()
        allowLaunchReturn.countDown()
        t.join(5_000)

        assertThat(t.isAlive).isFalse()
        assertThat(processDestroyed.count).isEqualTo(0)
        verify(exactly = 0) { notificationHandler.showCrashedNotification(any(), any()) }
        verify(exactly = 0) { app.startService(any()) }
    }

    @Test
    fun stopProcess_calledBeforeRunStarts_skipsLaunchingProcess() {
        val launchCount = AtomicInteger(0)
        val runnable =
            object : SyncthingRunnable(app, Command.main) {
                override fun setupAndLaunch(env: HashMap<String, String>): Process {
                    launchCount.incrementAndGet()
                    error("setupAndLaunch must not be called")
                }
            }

        runnable.stopProcess()
        val output = runnable.run(false)

        assertThat(output).isEmpty()
        assertThat(launchCount.get()).isEqualTo(0)
        verify(exactly = 0) { notificationHandler.showCrashedNotification(any(), any()) }
    }
}
