package com.nutomic.syncthingandroid.device

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.IBinder
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.activities.QRScannerActivity
import com.nutomic.syncthingandroid.activities.SyncConditionsActivity
import com.nutomic.syncthingandroid.activities.SyncthingActivity
import com.nutomic.syncthingandroid.folder.FolderActivity
import com.nutomic.syncthingandroid.fragments.DeviceIdDialogFragment
import com.nutomic.syncthingandroid.http.retrofit.DeviceRepository
import com.nutomic.syncthingandroid.http.retrofit.FolderRepository
import com.nutomic.syncthingandroid.http.retrofit.OptionsRepository
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.SyncthingService
import com.nutomic.syncthingandroid.service.SyncthingServiceBinder
import com.nutomic.syncthingandroid.util.Util
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shows device details and allows changing them. */
class DeviceActivity : SyncthingActivity() {

    @Inject lateinit var preferences: SharedPreferences
    @Inject lateinit var deviceRepository: DeviceRepository
    @Inject lateinit var folderRepository: FolderRepository
    @Inject lateinit var optionsRepository: OptionsRepository

    private val viewModel: DeviceViewModel by viewModels {
        DeviceViewModel.factory(
            sharedPreferences = preferences,
            launchArgs = readLaunchArgs(),
            deviceRepository = deviceRepository,
            folderRepository = folderRepository,
            optionsRepository = optionsRepository,
        )
    }

    private val backPressedCallback =
        object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                viewModel.onBackPressed()
            }
        }

    private val qrScannerLauncher =
        registerForActivityResult(StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val scannedDeviceId = result.data?.getStringExtra(QRScannerActivity.QR_RESULT_ARG)
            viewModel.onQrScanned(scannedDeviceId)
        }

    private val addFolderLauncher =
        registerForActivityResult(StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            viewModel.reloadFolders()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        (application as SyncthingApp).component().inject(this)
        super.onCreate(savedInstanceState)

        observeEffects()
        onBackPressedDispatcher.addCallback(this, backPressedCallback)

        val showQrScanner = !Util.isRunningOnTV(this)
        setContent {
            DeviceScreen(
                viewModel = viewModel,
                showQrScanner = showQrScanner,
                onScanQrClick = ::launchQrScanner,
                onAddFolderClick = ::launchAddFolder,
                onCustomSyncConditionsDialogClick = ::onCustomSyncConditionsDialogClick,
            )
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelConsentNotificationFrom(service)
    }

    override fun onServiceConnected(componentName: ComponentName, iBinder: IBinder) {
        super.onServiceConnected(componentName, iBinder)
        val syncthingService = (iBinder as SyncthingServiceBinder).service
        cancelConsentNotificationFrom(syncthingService)
    }

    private fun cancelConsentNotificationFrom(syncthingService: SyncthingService?) {
        val handler = syncthingService?.notificationHandler ?: return
        val tag = intent.getStringExtra(EXTRA_NOTIFICATION_TAG)
        if (!tag.isNullOrEmpty()) {
            handler.cancelConsentNotification(tag)
        } else {
            intent.getStringExtra(EXTRA_DEVICE_ID)?.let(handler::cancelPendingDeviceNotification)
        }
    }

    private fun readLaunchArgs(): DeviceLaunchArgs =
        DeviceLaunchArgs(
            isCreateMode = intent.getBooleanExtra(EXTRA_IS_CREATE, false),
            deviceId = intent.getStringExtra(EXTRA_DEVICE_ID),
            deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME),
        )

    private fun observeEffects() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                withContext(Dispatchers.Main.immediate) {
                    viewModel.effects.collect(::handleEffect)
                }
            }
        }
    }

    private fun handleEffect(effect: DeviceUiEffect) {
        when (effect) {
            is DeviceUiEffect.ShowToast -> {
                Toast.makeText(this, effect.resId, effect.length).show()
            }
            is DeviceUiEffect.Finish -> {
                effect.resultCode?.let(::setResult)
                finish()
            }
            is DeviceUiEffect.NavigateBack -> {
                backPressedCallback.isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
            is DeviceUiEffect.ShowDeviceIdQr -> {
                if (!supportFragmentManager.isStateSaved &&
                    supportFragmentManager.findFragmentByTag("DeviceIdDialog") == null
                ) {
                    DeviceIdDialogFragment.show(
                        supportFragmentManager,
                        effect.displayName,
                        effect.deviceId,
                        false,
                    )
                }
            }
        }
    }

    private fun launchQrScanner() {
        qrScannerLauncher.launch(QRScannerActivity.intent(this))
    }

    private fun launchAddFolder() {
        addFolderLauncher.launch(FolderActivity.createIntent(this))
    }

    private fun onCustomSyncConditionsDialogClick(deviceId: String, deviceName: String) {
        startActivity(
            SyncConditionsActivity.createIntent(
                this,
                Constants.PREF_OBJECT_PREFIX_DEVICE + deviceId,
                deviceName,
            ),
        )
    }

    companion object {
        const val EXTRA_NOTIFICATION_TAG = ".activities.DeviceActivity.NOTIFICATION_TAG"
        const val EXTRA_DEVICE_ID = ".activities.DeviceActivity.DEVICE_ID"
        const val EXTRA_DEVICE_NAME = ".activities.DeviceActivity.DEVICE_NAME"
        const val EXTRA_IS_CREATE = ".activities.DeviceActivity.IS_CREATE"
        const val DEVICE_ADD_CODE = 401

        @JvmStatic
        fun createIntent(context: Context): Intent =
            Intent(context, DeviceActivity::class.java).apply {
                putExtra(EXTRA_IS_CREATE, true)
            }
    }
}
