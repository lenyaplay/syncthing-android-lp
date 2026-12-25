package com.nutomic.syncthingandroid.activities;

import static com.nutomic.syncthingandroid.service.RunConditionMonitor.ACTION_SYNC_TRIGGER_FIRED;
import static com.nutomic.syncthingandroid.service.RunConditionMonitor.EXTRA_BEGIN_ACTIVE_TIME_WINDOW;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.activity.OnBackPressedCallback;
import androidx.compose.ui.platform.ComposeView;
import androidx.lifecycle.ViewModelProvider;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import com.nutomic.syncthingandroid.SyncthingApp;
import com.nutomic.syncthingandroid.folder.FolderScreen;
import com.nutomic.syncthingandroid.folder.FolderUiEffect;
import com.nutomic.syncthingandroid.folder.FolderUiState;
import com.nutomic.syncthingandroid.folder.FolderViewModel;
import com.nutomic.syncthingandroid.folder.PullOrderUi;
import com.nutomic.syncthingandroid.service.Constants;
import com.nutomic.syncthingandroid.service.SyncthingService;
import com.nutomic.syncthingandroid.service.SyncthingServiceBinder;
import com.nutomic.syncthingandroid.util.FileUtils;
import com.nutomic.syncthingandroid.util.FileUtils.ExternalStorageDirType;
import com.nutomic.syncthingandroid.util.Util;

import java.util.HashMap;
import java.util.Map;

import javax.inject.Inject;

/**
 * Shows folder details and allows changing them.
 */
public class FolderActivity extends SyncthingActivity {
    public static final String EXTRA_DEVICE_ID = ".activities.FolderActivity.DEVICE_ID";

    public static final String EXTRA_FOLDER_ID = ".activities.FolderActivity.FOLDER_ID";
    public static final String EXTRA_FOLDER_LABEL = ".activities.FolderActivity.FOLDER_LABEL";
    public static final String EXTRA_IS_CREATE = ".activities.FolderActivity.IS_CREATE";
    public static final String EXTRA_NOTIFICATION_ID = ".activities.FolderActivity.NOTIFICATION_ID";
    public static final String EXTRA_RECEIVE_ENCRYPTED = ".activities.FolderActivity.RECEIVE_ENCRYPTED";
    public static final String EXTRA_REMOTE_ENCRYPTED = ".activities.FolderActivity.REMOTE_ENCRYPTED";

    private static final String TAG = "FolderActivity";
    private static final int FILE_VERSIONING_DIALOG_REQUEST = 3454;
    private static final int PULL_ORDER_DIALOG_REQUEST = 3455;
    private static final int FOLDER_TYPE_DIALOG_REQUEST = 3456;
    private static final int CHOOSE_FOLDER_REQUEST = 3459;
    public static final int FOLDER_ADD_CODE = 402;

    @Inject
    SharedPreferences mPreferences;

    private final OnBackPressedCallback mBackPressedCallback = new OnBackPressedCallback(true) {
        @Override
        public void handleOnBackPressed() {
            if (viewModel != null) {
                viewModel.onBackPressed();
            }
        }
    };

    private FolderViewModel viewModel = null;

    public static Intent createIntent(Context context) {
        Intent intent = new Intent(context, FolderActivity.class);
        intent.putExtra(EXTRA_IS_CREATE, true);
        return intent;
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        EdgeToEdge.enable(this);
        super.onCreate(savedInstanceState);
        ((SyncthingApp) getApplication())
            .component()
            .inject(this);

        final var isCreateMode = getIntent().getBooleanExtra(EXTRA_IS_CREATE, false);
        viewModel = new ViewModelProvider(this, FolderViewModel.factory(mPreferences, isCreateMode)).get(
            FolderViewModel.class);

        viewModel.observeEffects(this, effect -> {
            if (effect instanceof FolderUiEffect.ShowToast toast) {
                Toast
                    .makeText(this, toast.getResId(), toast.getLength())
                    .show();
            } else if (effect instanceof FolderUiEffect.SendSyncTrigger) {
                LocalBroadcastManager lbm = LocalBroadcastManager.getInstance(getApplicationContext());
                Intent intent = new Intent(ACTION_SYNC_TRIGGER_FIRED);
                intent.putExtra(EXTRA_BEGIN_ACTIVE_TIME_WINDOW, true);
                lbm.sendBroadcast(intent);
            } else if (effect instanceof FolderUiEffect.Finish finish) {
                if (finish.getResultCode() != null) {
                    setResult(finish.getResultCode());
                }
                finish();
            } else if (effect instanceof FolderUiEffect.OpenFolderTypeDialog dialog) {
                Intent intent = new Intent(this, FolderTypeDialogActivity.class);
                intent.putExtra(FolderTypeDialogActivity.EXTRA_FOLDER_TYPE, dialog.getCurrentType());
                startActivityForResult(intent, FOLDER_TYPE_DIALOG_REQUEST);
            } else if (effect instanceof FolderUiEffect.NavigateBack) {
                mBackPressedCallback.setEnabled(false);
                getOnBackPressedDispatcher().onBackPressed();
            }
        });

        ComposeView composeView = new ComposeView(this);
        setContentView(composeView);
        FolderScreen.bind(
            composeView,
            viewModel,
            this::showAddDeviceDialog,
            this::onCustomSyncConditionsDialogClick,
            this::showPullOrderDialog,
            this::showVersioningDialog,
            this::onPathViewClick,
            this::onSelectAdvancedDirectoryClick,
            this::onSave,
            () -> viewModel.onDeleteConfirmed(getApi())
        );

        Intent intent = getIntent();
        viewModel.initialize(intent.getStringExtra(EXTRA_FOLDER_ID), intent.getStringExtra(EXTRA_FOLDER_LABEL),
            intent.getBooleanExtra(EXTRA_RECEIVE_ENCRYPTED, false), intent.getStringExtra(EXTRA_DEVICE_ID), getApi());

        // Register OnBackPressedCallback
        getOnBackPressedDispatcher().addCallback(this, mBackPressedCallback);
    }

    /**
     * Invoked after user clicked on the {#mPathView} label.
     */
    @SuppressLint("InlinedAPI")
    private void onPathViewClick() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);

        // Determine directory initialUri for SAF file picker dialog.
        // This has to be android.net.Uri as it implements a Parcelable.
        android.net.Uri initialUri = null;
        android.net.Uri externalFilesDirUri = FileUtils.getExternalFilesDirUri(FolderActivity.this,
            ExternalStorageDirType.INT_MEDIA);
        if (FileUtils.directoryUriExists(FolderActivity.this, externalFilesDirUri)) {
            initialUri = externalFilesDirUri;
        } else {
            android.net.Uri internalFilesDirUri = FileUtils.getInternalStorageRootUri();
            if (FileUtils.directoryUriExists(FolderActivity.this, internalFilesDirUri)) {
                initialUri = internalFilesDirUri;
            }
        }
        if (initialUri != null) {
            Log.v(TAG, "onPathViewClick: INITIAL_URI = " + initialUri);
            intent.putExtra("android.provider.extra.INITIAL_URI", initialUri);
        }

        // Display storage access framework directory picker UI.
        intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        intent.putExtra("android.content.extra.SHOW_ADVANCED", true);
        try {
            startActivityForResult(intent, CHOOSE_FOLDER_REQUEST);
        } catch (android.content.ActivityNotFoundException e) {
            Log.e(TAG, "onPathViewClick exception, falling back to built-in FolderPickerActivity.", e);
            startActivityForResult(FolderPickerActivity.createIntent(this, viewModel
                .getUiState()
                .getValue()
                .getDraft()
                .getPath(), null), FolderPickerActivity.DIRECTORY_REQUEST_CODE);
        }
    }

    /**
     * Open dialog if the user clicked on empty device list view.
     */
    private void showAddDeviceDialog() {
        startActivityForResult(DeviceActivity.createIntent(this), DeviceActivity.DEVICE_ADD_CODE);
    }

    /**
     * Invoked after user clicked on the {#mCustomSyncConditionsDialog} label.
     */
    private void onCustomSyncConditionsDialogClick() {
        FolderUiState state = viewModel
            .getUiState()
            .getValue();
        startActivityForResult(
            SyncConditionsActivity.createIntent(this, Constants.PREF_OBJECT_PREFIX_FOLDER + state
                .getDraft()
                .getId(), state
                .getDraft()
                .getLabel()
                .trim()), 0);
    }

    /**
     * Invoked after user clicked on the select advanced directory button.
     */
    private void onSelectAdvancedDirectoryClick() {
        String path = viewModel
            .getUiState()
            .getValue()
            .getDraft()
            .getPath();
        startActivityForResult(FolderPickerActivity.createIntent(this, path, null),
            FolderPickerActivity.DIRECTORY_REQUEST_CODE);
    }

    private void showPullOrderDialog() {
        PullOrderUi pullOrder = viewModel
            .getUiState()
            .getValue()
            .getDraft()
            .getPullOrder();
        String orderValue = pullOrder != null ? pullOrder.getApiValue() : PullOrderUi.RANDOM.getApiValue();
        Intent intent = new Intent(this, PullOrderDialogActivity.class);
        intent.putExtra(PullOrderDialogActivity.EXTRA_PULL_ORDER, orderValue);
        startActivityForResult(intent, PULL_ORDER_DIALOG_REQUEST);
    }

    private void showVersioningDialog() {
        Intent intent = new Intent(this, VersioningDialogActivity.class);
        intent.putExtras(getVersioningBundle());
        startActivityForResult(intent, FILE_VERSIONING_DIALOG_REQUEST);
    }

    private Bundle getVersioningBundle() {
        Bundle bundle = new Bundle();
        for (Map.Entry<String, String> entry : viewModel
            .getVersioningExtras()
            .entrySet()) {
            bundle.putString(entry.getKey(), entry.getValue());
        }
        return bundle;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        SyncthingService syncthingService = getService();
        if (syncthingService != null) {
            syncthingService
                .getNotificationHandler()
                .cancelConsentNotification(getIntent().getIntExtra(EXTRA_NOTIFICATION_ID, 0));
        }
    }

    /**
     * Register for service state change events.
     */
    @Override
    public void onServiceConnected(ComponentName componentName, IBinder iBinder) {
        super.onServiceConnected(componentName, iBinder);
        SyncthingServiceBinder syncthingServiceBinder = (SyncthingServiceBinder) iBinder;
        SyncthingService syncthingService = (SyncthingService) syncthingServiceBinder.getService();
        syncthingService
            .getNotificationHandler()
            .cancelConsentNotification(getIntent().getIntExtra(EXTRA_NOTIFICATION_ID, 0));
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode == Activity.RESULT_OK && requestCode == CHOOSE_FOLDER_REQUEST) {
            Uri uri = data.getData();
            if (uri == null) {
                return;
            }
            String targetPath = FileUtils.getAbsolutePathFromSAFUri(FolderActivity.this, uri);
            if (targetPath != null) {
                targetPath = Util.formatPath(targetPath);
            }
            viewModel.onSafFolderSelected(uri, targetPath);
        } else if (resultCode == Activity.RESULT_OK && requestCode == FolderPickerActivity.DIRECTORY_REQUEST_CODE) {
            String rawPath = data.getStringExtra(FolderPickerActivity.EXTRA_RESULT_DIRECTORY);
            viewModel.onDirectoryPicked(rawPath);
        } else if (resultCode == Activity.RESULT_OK && requestCode == FILE_VERSIONING_DIALOG_REQUEST) {
            Bundle extras = data.getExtras();
            if (extras != null) {
                String type = extras.getString("type");
                Map<String, String> params = new HashMap<>();
                for (String key : extras.keySet()) {
                    if (!"type".equals(key)) {
                        params.put(key, extras.getString(key));
                    }
                }
                viewModel.onVersioningChanged(type, params);
            }
        } else if (resultCode == Activity.RESULT_OK && requestCode == FOLDER_TYPE_DIALOG_REQUEST) {
            String newFolderType = data.getStringExtra(FolderTypeDialogActivity.EXTRA_RESULT_FOLDER_TYPE);
            viewModel.onFolderTypeSelected(newFolderType);
        } else if (resultCode == Activity.RESULT_OK && requestCode == PULL_ORDER_DIALOG_REQUEST) {
            final var newPullOrder = data.getStringExtra(PullOrderDialogActivity.EXTRA_RESULT_PULL_ORDER);
            viewModel.onPullOrderChanged(newPullOrder);
        } else if (resultCode == Activity.RESULT_OK && requestCode == DeviceActivity.DEVICE_ADD_CODE) {
            viewModel.reloadDevices(getApi());
        }
    }

    private void onSave() {
        viewModel.save(getApi());
    }
}
