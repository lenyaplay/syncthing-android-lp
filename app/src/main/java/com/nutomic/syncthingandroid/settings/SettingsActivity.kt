package com.nutomic.syncthingandroid.settings

import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.activities.LogActivity
import com.nutomic.syncthingandroid.activities.ThemedAppCompatActivity
import com.nutomic.syncthingandroid.http.retrofit.DeviceRepository
import com.nutomic.syncthingandroid.http.retrofit.FolderRepository
import com.nutomic.syncthingandroid.http.retrofit.GuiRepository
import com.nutomic.syncthingandroid.http.retrofit.IgnoredConfigRepository
import com.nutomic.syncthingandroid.http.retrofit.OptionsRepository
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState
import com.nutomic.syncthingandroid.http.retrofit.SystemRepository
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.HttpsCertificateManager
import com.nutomic.syncthingandroid.service.RunConditionController
import com.nutomic.syncthingandroid.service.SyncthingProcessController
import com.nutomic.syncthingandroid.service.SyncthingService
import com.nutomic.syncthingandroid.settings.syncthingoptions.SettingsSyncthingOptionsViewModel
import com.nutomic.syncthingandroid.theme.ApplicationTheme
import com.nutomic.syncthingandroid.util.LocalActivityScope
import jakarta.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import me.zhanghai.compose.preference.Preferences
import me.zhanghai.compose.preference.ProvidePreferenceLocals

val LocalSyncthingConnectionState =
    staticCompositionLocalOf<SyncthingConnectionState> { SyncthingConnectionState.Offline.Disabled }

class SettingsActivity : ThemedAppCompatActivity() {
    private val aboutViewModel: SettingsAboutViewModel by viewModels {
        val appContext = applicationContext
        val appVersion =
            try {
                val packageInfo =
                    appContext.packageManager.getPackageInfo(appContext.packageName, 0)
                "v${packageInfo.versionName}"
            } catch (e: PackageManager.NameNotFoundException) {
                Log.e(TAG, "Failed to get app version name", e)
                null
            }
        SettingsAboutViewModel.factory(
            connectionState = syncthingClientHolder.connectionState,
            prefs = sharedPreferences,
            dbDir = Constants.getIndexDbFolder(appContext),
            appVersion = appVersion,
        )
    }
    private val settingsSyncthingOptionsViewModel: SettingsSyncthingOptionsViewModel by viewModels {
        SettingsSyncthingOptionsViewModel.factory(
            optionsRepository = optionsRepository,
            guiRepository = guiRepository,
            deviceRepository = deviceRepository,
            folderRepository = folderRepository,
            ignoredConfigRepository = ignoredConfigRepository,
            systemRepository = systemRepository,
            connectionState = syncthingClientHolder.connectionState,
        )
    }
    private val userInterfaceViewModel: SettingsUserInterfaceViewModel by viewModels {
        SettingsUserInterfaceViewModel.factory(
            sharedPreferences = sharedPreferences,
            guiRepository = guiRepository,
        )
    }

    private val importExportViewModel: SettingsImportExportViewModel by viewModels {
        SettingsImportExportViewModel.factory(
            processController = processController,
            connectionState = syncthingClientHolder.connectionState,
            sharedPreferences = sharedPreferences,
        )
    }

    private val customCertificateViewModel: SettingsCustomCertificateViewModel by viewModels {
        SettingsCustomCertificateViewModel.factory(
            httpsCertificateManager = httpsCertificateManager,
            connectionState = syncthingClientHolder.connectionState,
            certFile = Constants.getHttpsCertFile(applicationContext),
        )
    }

    @Inject lateinit var syncthingClientHolder: SyncthingClientHolder
    @Inject lateinit var processController: SyncthingProcessController
    @Inject lateinit var runConditionController: RunConditionController
    @Inject lateinit var httpsCertificateManager: HttpsCertificateManager
    @Inject lateinit var sharedPreferences: SharedPreferences
    @Inject lateinit var optionsRepository: OptionsRepository
    @Inject lateinit var guiRepository: GuiRepository
    @Inject lateinit var deviceRepository: DeviceRepository
    @Inject lateinit var folderRepository: FolderRepository
    @Inject lateinit var ignoredConfigRepository: IgnoredConfigRepository
    @Inject lateinit var systemRepository: SystemRepository
    lateinit var prefFlow: MutableStateFlow<Preferences>

    override fun onCreate(savedInstanceState: Bundle?) {
        (application as SyncthingApp).component().inject(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val activityScope = this.lifecycleScope
        prefFlow = createPreferenceFlow(sharedPreferences, activityScope)

        val routeStr = intent.getStringExtra(EXTRA_START_DESTINATION)
        val startDestination: SettingsRoute = SettingsRoute.fromString(routeStr)

        setContent {
            val backStack = rememberSettingsNavBackStack(startDestination)
            val navigator =
                remember(backStack) {
                    object : Navigator<SettingsRoute> {
                        override fun navigateTo(route: SettingsRoute) {
                            backStack.add(route)
                        }

                        override fun navigateBack() {
                            if (backStack.size == 1) {
                                finish()
                            } else {
                                backStack.removeLastOrNull()
                            }
                        }

                        override fun navigateUp() {
                            finish()
                        }
                    }
                }

            LaunchedEffect(importExportViewModel) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    importExportViewModel.effects.collect { effect ->
                        when (effect) {
                            is SettingsImportExportEffect.ShowToast -> {
                                Toast.makeText(
                                        this@SettingsActivity,
                                        effect.messageRes,
                                        Toast.LENGTH_LONG,
                                    )
                                    .show()
                            }
                            is SettingsImportExportEffect.ApplyNightMode -> {
                                AppCompatDelegate.setDefaultNightMode(effect.nightMode)
                            }
                            SettingsImportExportEffect.NavigateUp -> {
                                if (backStack.lastOrNull() == SettingsRoute.ImportExport) {
                                    navigator.navigateUp()
                                }
                            }
                            SettingsImportExportEffect.OpenLogs -> {
                                if (backStack.lastOrNull() == SettingsRoute.ImportExport) {
                                    startActivity(Intent(this@SettingsActivity, LogActivity::class.java))
                                }
                            }
                        }
                    }
                }
            }

            LaunchedEffect(customCertificateViewModel) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                    customCertificateViewModel.effects.collect { effect ->
                        when (effect) {
                            is SettingsCustomCertificateEffect.ShowToast -> {
                                Toast.makeText(
                                        applicationContext,
                                        effect.messageRes,
                                        Toast.LENGTH_LONG,
                                    )
                                    .show()
                            }
                            SettingsCustomCertificateEffect.NavigateUp -> {
                                if (backStack.lastOrNull() == SettingsRoute.CustomCertificate) {
                                    navigator.navigateUp()
                                }
                            }
                        }
                    }
                }
            }

            ApplicationTheme {
                val connectionState by
                    syncthingClientHolder.connectionState.collectAsStateWithLifecycle()
                CompositionLocalProvider(
                    LocalActivityScope provides activityScope,
                    LocalSettingsNavigator provides navigator,
                    LocalSyncthingConnectionState provides connectionState,
                ) {
                    ProvidePreferenceLocals(flow = prefFlow) {
                        SettingsNavDisplay(
                            aboutViewModel = { aboutViewModel },
                            settingsSyncthingOptionsViewModel = {
                                settingsSyncthingOptionsViewModel
                            },
                            userInterfaceViewModel = { userInterfaceViewModel },
                            importExportViewModel = { importExportViewModel },
                            customCertificateViewModel = { customCertificateViewModel },
                            onEvaluateRunConditions = runConditionController::evaluate,
                            onResetDatabase = processController::requestResetDatabase,
                            onResetDeltas = ::resetDeltas,
                            backStack = backStack,
                        )
                    }
                }
            }
        }
    }

    private fun resetDeltas() {
        if (!processController.requestResetDeltas()) {
            val intent = Intent(this, SyncthingService::class.java).apply {
                action = SyncthingService.ACTION_RESET_DELTAS
            }
            startService(intent)
        }
    }

    override fun onStop() {
        processController.refreshNotification()
        super.onStop()
    }

    companion object {
        private const val TAG = "SettingsActivity"
        const val EXTRA_START_DESTINATION =
            "com.nutomic.syncthingandroid.settings.EXTRA_START_DESTINATION"
    }
}
