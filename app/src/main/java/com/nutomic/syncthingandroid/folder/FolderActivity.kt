package com.nutomic.syncthingandroid.folder

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.nutomic.syncthingandroid.SyncthingApp
import com.nutomic.syncthingandroid.device.DeviceActivity
import com.nutomic.syncthingandroid.activities.FolderPickerActivity
import com.nutomic.syncthingandroid.activities.FolderTypeDialogActivity
import com.nutomic.syncthingandroid.activities.PullOrderDialogActivity
import com.nutomic.syncthingandroid.activities.SyncConditionsActivity
import com.nutomic.syncthingandroid.activities.SyncthingActivity
import com.nutomic.syncthingandroid.activities.VersioningDialogActivity
import com.nutomic.syncthingandroid.http.retrofit.DeviceRepository
import com.nutomic.syncthingandroid.http.retrofit.FolderRepository
import com.nutomic.syncthingandroid.service.Constants
import com.nutomic.syncthingandroid.service.RunConditionMonitor.ACTION_SYNC_TRIGGER_FIRED
import com.nutomic.syncthingandroid.service.RunConditionMonitor.EXTRA_BEGIN_ACTIVE_TIME_WINDOW
import com.nutomic.syncthingandroid.service.SyncthingService
import com.nutomic.syncthingandroid.service.SyncthingServiceBinder
import com.nutomic.syncthingandroid.util.FileUtils
import com.nutomic.syncthingandroid.util.FileUtils.ExternalStorageDirType
import com.nutomic.syncthingandroid.util.Util
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shows folder details and allows changing them. */
class FolderActivity : SyncthingActivity() {

    @Inject lateinit var preferences: SharedPreferences
    @Inject lateinit var folderRepository: FolderRepository
    @Inject lateinit var deviceRepository: DeviceRepository
    private val viewModel: FolderViewModel by viewModels {
        FolderViewModel.factory(
            sharedPreferences = preferences,
            launchArgs = readLaunchArgs(),
            folderRepository = folderRepository,
            deviceRepository = deviceRepository,
        )
    }

    private val backPressedCallback =
        object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                viewModel.onBackPressed()
            }
        }

    private val safFolderLauncher =
        registerForActivityResult(StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val uri = result.data?.data ?: return@registerForActivityResult
            val targetPath =
                try {
                    FileUtils.getAbsolutePathFromSAFUri(this, uri)?.let(Util::formatPath)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Invalid SAF URI returned: $uri", e)
                    null
                } catch (e: SecurityException) {
                    Log.w(TAG, "No permission for SAF URI returned: $uri", e)
                    null
                }
            viewModel.onSafFolderSelected(uri, targetPath)
        }

    private val directoryPickerLauncher =
        registerForActivityResult(StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val rawPath = result.data?.getStringExtra(FolderPickerActivity.EXTRA_RESULT_DIRECTORY)
            viewModel.onDirectoryPicked(rawPath)
        }

    private val versioningLauncher =
        registerForActivityResult(StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val extras = result.data?.extras ?: return@registerForActivityResult
            val type = extras.getString("type")
            val params = buildMap {
                for (key in extras.keySet()) {
                    if (key != "type") {
                        put(key, extras.getString(key))
                    }
                }
            }
            viewModel.onVersioningChanged(type, params)
        }

    private val folderTypeLauncher =
        registerForActivityResult(StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val newFolderType =
                result.data?.getStringExtra(FolderTypeDialogActivity.EXTRA_RESULT_FOLDER_TYPE)
            viewModel.onFolderTypeSelected(newFolderType)
        }

    private val pullOrderLauncher =
        registerForActivityResult(StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val newPullOrder =
                result.data?.getStringExtra(PullOrderDialogActivity.EXTRA_RESULT_PULL_ORDER)
            viewModel.onPullOrderChanged(newPullOrder)
        }

    private val addDeviceLauncher =
        registerForActivityResult(StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            viewModel.reloadDevices()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        (application as SyncthingApp).component().inject(this)
        super.onCreate(savedInstanceState)

        observeEffects()
        onBackPressedDispatcher.addCallback(this, backPressedCallback)

        setContent {
            FolderScreen(
                viewModel = viewModel,
                onAddDeviceClick = ::showAddDeviceDialog,
                onCustomSyncConditionsDialogClick = ::onCustomSyncConditionsDialogClick,
                onPullOrderClick = ::showPullOrderDialog,
                onVersioningClick = ::showVersioningDialog,
                onDirectoryClick = ::onPathViewClick,
                onAdvancedDirectoryClick = ::onSelectAdvancedDirectoryClick,
                onSaveClick = viewModel::save,
                onDeleteConfirmed = viewModel::onDeleteConfirmed,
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
            val deviceId = intent.getStringExtra(EXTRA_DEVICE_ID)
            val folderId = intent.getStringExtra(EXTRA_FOLDER_ID)
            if (!deviceId.isNullOrEmpty() && !folderId.isNullOrEmpty()) {
                handler.cancelPendingFolderNotification(deviceId, folderId)
            }
        }
    }

    private fun readLaunchArgs(): FolderLaunchArgs =
        FolderLaunchArgs(
            isCreateMode = intent.getBooleanExtra(EXTRA_IS_CREATE, false),
            folderId = intent.getStringExtra(EXTRA_FOLDER_ID),
            folderLabel = intent.getStringExtra(EXTRA_FOLDER_LABEL),
            receiveEncrypted = intent.getBooleanExtra(EXTRA_RECEIVE_ENCRYPTED, false),
            shareDeviceId = intent.getStringExtra(EXTRA_DEVICE_ID),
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

    private fun handleEffect(effect: FolderUiEffect) {
        when (effect) {
            is FolderUiEffect.ShowToast -> {
                Toast.makeText(this, effect.resId, effect.length).show()
            }
            is FolderUiEffect.SendSyncTrigger -> {
                val lbm = LocalBroadcastManager.getInstance(applicationContext)
                val triggerIntent =
                    Intent(ACTION_SYNC_TRIGGER_FIRED).apply {
                        putExtra(EXTRA_BEGIN_ACTIVE_TIME_WINDOW, true)
                    }
                lbm.sendBroadcast(triggerIntent)
            }
            is FolderUiEffect.Finish -> {
                effect.resultCode?.let(::setResult)
                finish()
            }
            is FolderUiEffect.OpenFolderTypeDialog -> {
                val dialogIntent =
                    Intent(this, FolderTypeDialogActivity::class.java).apply {
                        putExtra(FolderTypeDialogActivity.EXTRA_FOLDER_TYPE, effect.currentType)
                    }
                folderTypeLauncher.launch(dialogIntent)
            }
            is FolderUiEffect.NavigateBack -> {
                backPressedCallback.isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
    }

    private fun onPathViewClick(fallbackPath: String) {
        val safIntent =
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                val externalFilesDirUri =
                    FileUtils.getExternalFilesDirUri(
                        this@FolderActivity,
                        ExternalStorageDirType.INT_MEDIA,
                    )
                val internalFilesDirUri = FileUtils.getInternalStorageRootUri()
                val initialUri =
                    when {
                        externalFilesDirUri != null &&
                            FileUtils.directoryUriExists(
                                this@FolderActivity,
                                externalFilesDirUri,
                            ) -> externalFilesDirUri
                        internalFilesDirUri != null &&
                            FileUtils.directoryUriExists(
                                this@FolderActivity,
                                internalFilesDirUri,
                            ) -> internalFilesDirUri
                        else -> null
                    }
                if (initialUri != null) {
                    Log.v(TAG, "onPathViewClick: INITIAL_URI = $initialUri")
                    putExtra("android.provider.extra.INITIAL_URI", initialUri)
                }
                putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                putExtra("android.content.extra.SHOW_ADVANCED", true)
            }

        try {
            safFolderLauncher.launch(safIntent)
        } catch (e: ActivityNotFoundException) {
            Log.e(
                TAG,
                "onPathViewClick exception, falling back to built-in FolderPickerActivity.",
                e,
            )
            directoryPickerLauncher.launch(
                FolderPickerActivity.createIntent(this, fallbackPath, null),
            )
        }
    }

    private fun showAddDeviceDialog() {
        addDeviceLauncher.launch(DeviceActivity.createIntent(this))
    }

    private fun onCustomSyncConditionsDialogClick(folderId: String, folderLabel: String) {
        startActivity(
            SyncConditionsActivity.createIntent(
                this,
                Constants.PREF_OBJECT_PREFIX_FOLDER + folderId,
                folderLabel,
            ),
        )
    }

    private fun onSelectAdvancedDirectoryClick(currentPath: String) {
        directoryPickerLauncher.launch(FolderPickerActivity.createIntent(this, currentPath, null))
    }

    private fun showPullOrderDialog(orderValue: String) {
        val dialogIntent =
            Intent(this, PullOrderDialogActivity::class.java).apply {
                putExtra(PullOrderDialogActivity.EXTRA_PULL_ORDER, orderValue)
            }
        pullOrderLauncher.launch(dialogIntent)
    }

    private fun showVersioningDialog(extras: Map<String, String>) {
        val bundle =
            Bundle().apply {
                extras.forEach { (key, value) -> putString(key, value) }
            }
        val dialogIntent =
            Intent(this, VersioningDialogActivity::class.java).apply {
                putExtras(bundle)
            }
        versioningLauncher.launch(dialogIntent)
    }

    companion object {
        const val EXTRA_DEVICE_ID = ".activities.FolderActivity.DEVICE_ID"
        const val EXTRA_FOLDER_ID = ".activities.FolderActivity.FOLDER_ID"
        const val EXTRA_FOLDER_LABEL = ".activities.FolderActivity.FOLDER_LABEL"
        const val EXTRA_IS_CREATE = ".activities.FolderActivity.IS_CREATE"
        const val EXTRA_NOTIFICATION_TAG = ".activities.FolderActivity.NOTIFICATION_TAG"
        const val EXTRA_RECEIVE_ENCRYPTED = ".activities.FolderActivity.RECEIVE_ENCRYPTED"
        const val FOLDER_ADD_CODE = 402

        private const val TAG = "FolderActivity"

        @JvmStatic
        fun createIntent(context: Context): Intent =
            Intent(context, FolderActivity::class.java).apply {
                putExtra(EXTRA_IS_CREATE, true)
            }
    }
}
