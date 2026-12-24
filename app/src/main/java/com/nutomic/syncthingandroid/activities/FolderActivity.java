package com.nutomic.syncthingandroid.activities;

import static com.nutomic.syncthingandroid.service.RunConditionMonitor.ACTION_SYNC_TRIGGER_FIRED;
import static com.nutomic.syncthingandroid.service.RunConditionMonitor.EXTRA_BEGIN_ACTIVE_TIME_WINDOW;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AlertDialog;
import androidx.compose.ui.platform.ComposeView;
import androidx.lifecycle.ViewModelProvider;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.SyncthingApp;
import com.nutomic.syncthingandroid.activities.folderactivity.FolderDevicesSection;
import com.nutomic.syncthingandroid.activities.folderactivity.FolderDialog;
import com.nutomic.syncthingandroid.activities.folderactivity.FolderUiEffect;
import com.nutomic.syncthingandroid.activities.folderactivity.FolderUiState;
import com.nutomic.syncthingandroid.activities.folderactivity.FolderViewModel;
import com.nutomic.syncthingandroid.activities.folderactivity.PullOrderUi;
import com.nutomic.syncthingandroid.service.Constants;
import com.nutomic.syncthingandroid.service.SyncthingService;
import com.nutomic.syncthingandroid.service.SyncthingServiceBinder;
import com.nutomic.syncthingandroid.util.FileUtils;
import com.nutomic.syncthingandroid.util.FileUtils.ExternalStorageDirType;
import com.nutomic.syncthingandroid.util.TextWatcherAdapter;
import com.nutomic.syncthingandroid.util.Util;

import org.jetbrains.annotations.NotNull;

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
    private EditText mLabelView;
    private EditText mIdView;
    private TextView mPathView;
    private View mSelectAdvancedDirectory;
    private View mSavingOverlay;

    @Inject
    SharedPreferences mPreferences;

    public boolean isCreateMode() {
        return viewModel.isCreateMode();
    }

    private Dialog mActiveDialog;
    private FolderDialog mRenderedDialog = null;

    private final OnBackPressedCallback mBackPressedCallback = new OnBackPressedCallback(true) {
        @Override
        public void handleOnBackPressed() {
            if (viewModel != null) {
                viewModel.onBackPressed();
            }
        }
    };

    private static void setTextSilent(EditText view, TextWatcher watcher, String text) {
        String safeText = text != null ? text : "";
        if (!view
            .getText()
            .toString()
            .equals(safeText)) {
            view.removeTextChangedListener(watcher);
            view.setText(safeText);
            view.setSelection(safeText.length());
            view.addTextChangedListener(watcher);
        }
    }
    private final TextWatcher mLabelTextWatcher = new TextWatcherAdapter() {
        @Override
        public void afterTextChanged(Editable s) {
            final var newLabel = mLabelView
                .getText()
                .toString();
            viewModel.onLabelChanged(newLabel);
        }
    };

    private final TextWatcher mIdTextWatcher = new TextWatcherAdapter() {
        @Override
        public void afterTextChanged(Editable s) {
            final var newId = mIdView
                .getText()
                .toString();
            viewModel.onIdChanged(newId);
        }
    };
    private FolderViewModel viewModel = null;

//    private final CompoundButton.OnCheckedChangeListener mCheckedListener =
//        new CompoundButton.OnCheckedChangeListener() {
//        @Override
//        public void onCheckedChanged(CompoundButton view, boolean isChecked) {
//            int id = view.getId();
//            if (id == R.id.customSyncConditionsSwitch) {
//                viewModel.onCustomSyncConditionChanged(isChecked);
//            } else if (id == R.id.runScriptSwitch) {
//                viewModel.onRunScriptChanged(isChecked);
//            }
//        }
//    };

    public static Intent createIntent(Context context) {
        Intent intent = new Intent(context, FolderActivity.class);
        intent.putExtra(EXTRA_IS_CREATE, true);
        return intent;
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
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
        setContentView(R.layout.activity_folder);

        setTitle(isCreateMode() ? R.string.create_folder : R.string.edit_folder);

        mLabelView = findViewById(R.id.label);
        mIdView = findViewById(R.id.id);

        mLabelView.addTextChangedListener(mLabelTextWatcher);
        mIdView.addTextChangedListener(mIdTextWatcher);

        mPathView = findViewById(R.id.directoryTextView);
        mSelectAdvancedDirectory = findViewById(R.id.selectAdvancedDirectory);
        mSavingOverlay = findViewById(R.id.savingOverlay);
        viewModel.observeSavingOverlay(this, isSaving -> {
            if (mSavingOverlay == null) return;
            mSavingOverlay.setVisibility(isSaving ? View.VISIBLE : View.GONE);
            invalidateOptionsMenu();
        });

        viewModel.observeUiState(this, this::render);

        if (mSavingOverlay != null && mSavingOverlay.getBackground() != null) {
            mSavingOverlay
                .getBackground()
                .mutate()
                .setAlpha(210);
        }

        mSelectAdvancedDirectory.setOnClickListener(view -> onSelectAdvancedDirectoryClick());

        mPathView.setOnClickListener(view -> onPathViewClick());

        ComposeView devicesComposeView = findViewById(R.id.devicesComposeView);
        FolderDevicesSection.bind(devicesComposeView, viewModel, this::showAddDeviceDialog,
            this::onCustomSyncConditionsDialogClick, this::showPullOrderDialog, this::showVersioningDialog);

        Intent intent = getIntent();
        viewModel.initialize(intent.getStringExtra(EXTRA_FOLDER_ID), intent.getStringExtra(EXTRA_FOLDER_LABEL),
            intent.getBooleanExtra(EXTRA_RECEIVE_ENCRYPTED, false), intent.getStringExtra(EXTRA_DEVICE_ID), getApi());

        // Open keyboard on label view in edit mode.
        mLabelView.requestFocus();

        // Register OnBackPressedCallback
        getOnBackPressedDispatcher().addCallback(this, mBackPressedCallback);
    }


    private void render(@NotNull FolderUiState state) {
        setTextSilent(mLabelView, mLabelTextWatcher, state.getLabel());
        setTextSilent(mIdView, mIdTextWatcher, state.getId());

        boolean idEditable = state.isIdEditable();
        // Add how work explanation
        if (mIdView.isEnabled() != idEditable) {
            mIdView.setEnabled(idEditable);
            mIdView.setFocusable(idEditable);
            mIdView.setFocusableInTouchMode(idEditable);
        }

        boolean pathEditable = state.isPathEditable();
        if (mPathView.isEnabled() != pathEditable) {
            mPathView.setFocusable(pathEditable);
            mPathView.setEnabled(pathEditable);
        }
        // Android 11 disallows selecting the "Downloads" and the emulated storage root directory.
        final var selectAdvancedDirectoryVisibility =
            state.isPathEditable() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ? View.VISIBLE : View.GONE;
        mSelectAdvancedDirectory.setVisibility(selectAdvancedDirectoryVisibility);

        if (!mPathView
            .getText()
            .toString()
            .equals(state.getPath())) {
            mPathView.setText(state.getPath());
        }

        FolderDialog dialog = state.getActiveDialog();
        if (dialog != mRenderedDialog) {
            mRenderedDialog = dialog;
            Util.dismissDialogSafe(mActiveDialog, this);
            mActiveDialog = null;

            if (dialog == FolderDialog.DELETE) {
                mActiveDialog = new AlertDialog.Builder(this)
                    .setMessage(R.string.remove_folder_confirm)
                    .setPositiveButton(android.R.string.yes, (d, i) -> viewModel.onDeleteConfirmed(getApi()))
                    .setNegativeButton(android.R.string.no, (d, i) -> viewModel.onDialogDismissed())
                    .setOnCancelListener(d -> viewModel.onDialogDismissed())
                    .show();
            } else if (dialog == FolderDialog.DISCARD) {
                mActiveDialog = new AlertDialog.Builder(this)
                    .setMessage(R.string.dialog_discard_changes)
                    .setPositiveButton(android.R.string.ok, (d, i) -> viewModel.onDiscardConfirmed())
                    .setNegativeButton(android.R.string.cancel, (d, i) -> viewModel.onDialogDismissed())
                    .setOnCancelListener(d -> viewModel.onDialogDismissed())
                    .show();
            }
        }
    }

    /**
     * Invoked after user clicked on the {@link #mPathView} label.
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
            SyncConditionsActivity.createIntent(this, Constants.PREF_OBJECT_PREFIX_FOLDER + state.getId(), state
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
            .getPath();
        startActivityForResult(FolderPickerActivity.createIntent(this, path, null),
            FolderPickerActivity.DIRECTORY_REQUEST_CODE);
    }

    private void showPullOrderDialog() {
        PullOrderUi pullOrder = viewModel
            .getUiState()
            .getValue()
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
        mLabelView.removeTextChangedListener(mLabelTextWatcher);
        mIdView.removeTextChangedListener(mIdTextWatcher);
//        mEditIgnoreListContent.removeTextChangedListener(mIgnoreListContentTextWatcher);
        Util.dismissDialogSafe(mActiveDialog, this);
        mActiveDialog = null;
        mRenderedDialog = null;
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
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.folder_settings, menu);
        return super.onCreateOptionsMenu(menu);
    }

    @Override
    public boolean onPrepareOptionsMenu(Menu menu) {
        MenuItem saveItem = menu.findItem(R.id.save);
        saveItem.setTitle(isCreateMode() ? R.string.create : R.string.save_title);
        saveItem.setEnabled(!(viewModel != null && viewModel.isSaving()));
        MenuItem removeItem = menu.findItem(R.id.remove);
        removeItem.setVisible(!isCreateMode());
        removeItem.setEnabled(!(viewModel != null && viewModel.isSaving()));
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (viewModel != null && viewModel.isSaving()) {
            return true;
        }
        int itemId = item.getItemId();
        if (itemId == R.id.save) {
            onSave();
            return true;
        } else if (itemId == R.id.remove) {
            viewModel.onDeleteClicked();
            return true;
        } else if (itemId == android.R.id.home) {
            mBackPressedCallback.handleOnBackPressed();
            return true;
        }
        return super.onOptionsItemSelected(item);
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
