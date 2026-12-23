package com.nutomic.syncthingandroid.activities;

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
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.DrawableRes;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.documentfile.provider.DocumentFile;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import com.google.gson.Gson;
import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.SyncthingApp;
import com.nutomic.syncthingandroid.activities.folderactivity.FolderViewModel;
import com.nutomic.syncthingandroid.model.Device;
import com.nutomic.syncthingandroid.model.Folder;
import com.nutomic.syncthingandroid.model.FolderIgnoreList;
import com.nutomic.syncthingandroid.model.SharedWithDevice;
import com.nutomic.syncthingandroid.service.Constants;
import com.nutomic.syncthingandroid.service.RestApi;
import com.nutomic.syncthingandroid.service.SyncthingService;
import com.nutomic.syncthingandroid.service.SyncthingServiceBinder;
import com.nutomic.syncthingandroid.util.ConfigRouter;
import com.nutomic.syncthingandroid.util.FileUtils;
import com.nutomic.syncthingandroid.util.FileUtils.ExternalStorageDirType;
import com.nutomic.syncthingandroid.util.TextWatcherAdapter;
import com.nutomic.syncthingandroid.util.Util;

import java.io.File;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import javax.inject.Inject;

import static android.util.TypedValue.COMPLEX_UNIT_DIP;
import static android.view.Gravity.CENTER_VERTICAL;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;
import static androidx.core.view.MarginLayoutParamsCompat.setMarginEnd;
import static androidx.core.view.MarginLayoutParamsCompat.setMarginStart;

import static com.nutomic.syncthingandroid.service.RunConditionMonitor.ACTION_SYNC_TRIGGER_FIRED;
import static com.nutomic.syncthingandroid.service.RunConditionMonitor.EXTRA_BEGIN_ACTIVE_TIME_WINDOW;

import kotlin.Unit;

/**
 * Shows folder details and allows changing them.
 */
public class FolderActivity extends SyncthingActivity {
    public static final String EXTRA_DEVICE_ID =
            ".activities.FolderActivity.DEVICE_ID";

    public static final String EXTRA_FOLDER_ID =
            ".activities.FolderActivity.FOLDER_ID";
    public static final String EXTRA_FOLDER_LABEL =
            ".activities.FolderActivity.FOLDER_LABEL";
    public static final String EXTRA_IS_CREATE =
            ".activities.FolderActivity.IS_CREATE";
    public static final String EXTRA_NOTIFICATION_ID =
            ".activities.FolderActivity.NOTIFICATION_ID";
    public static final String EXTRA_RECEIVE_ENCRYPTED =
            ".activities.FolderActivity.RECEIVE_ENCRYPTED";
    public static final String EXTRA_REMOTE_ENCRYPTED =
            ".activities.FolderActivity.REMOTE_ENCRYPTED";

    private static final String TAG = "FolderActivity";

    private static final String IS_SHOWING_DELETE_DIALOG = "DELETE_FOLDER_DIALOG_STATE";
    private static final String IS_SHOW_DISCARD_DIALOG = "DISCARD_FOLDER_DIALOG_STATE";

    private static final int FILE_VERSIONING_DIALOG_REQUEST = 3454;
    private static final int PULL_ORDER_DIALOG_REQUEST = 3455;
    private static final int FOLDER_TYPE_DIALOG_REQUEST = 3456;
    private static final int CHOOSE_FOLDER_REQUEST = 3459;

    public static final int FOLDER_ADD_CODE = 402;

    private ConfigRouter mConfig;

    private Folder getFolder() {
        return viewModel.getFolder();
    }

    public void setFolder(Folder folder) {
        viewModel.setFolder(folder);
    }

    public Uri getFolderUri() {
        return viewModel.getFolderUri();
    }

    public void setFolderUri(Uri mFolderUri) {
        viewModel.setFolderUri(mFolderUri);
    }

    public Boolean canWriteToPath() {
        return viewModel.getCanWriteToPath();
    }

    public void setCanWriteToPath(Boolean mCanWriteToPath) {
        viewModel.setCanWriteToPath(mCanWriteToPath);
    }

    private EditText mLabelView;
    private EditText mIdView;
    private TextView mPathView;
    private View mSelectAdvancedDirectory;
    private TextView mAccessExplanationView;
    private TextView mFolderTypeTitleView;
    private TextView mFolderTypeView;
    private TextView mFolderTypeDescriptionView;
    private ViewGroup mDevicesContainer;
    private SwitchCompat mFolderFileWatcher;
    private SwitchCompat mFolderPaused;
    private SwitchCompat mCustomSyncConditionsSwitch;
    private TextView mCustomSyncConditionsDescription;
    private TextView mCustomSyncConditionsDialog;
    private ViewGroup mPullOrderContainer;
    private TextView mPullOrderTypeView;
    private TextView mPullOrderDescriptionView;
    private TextView mVersioningDescriptionView;
    private TextView mVersioningTypeView;
    private ViewGroup mIgnoreDeleteContainer;
    private SwitchCompat mRunScriptSwitch;
    private ViewGroup mRunScriptContainer;
    private SwitchCompat mIgnoreDelete;
    private TextView mEditIgnoreListTitle;
    private EditText mEditIgnoreListContent;
    private View mSavingOverlay;

    @Inject
    SharedPreferences mPreferences;

    public boolean isExpertModeEnabled() {
        return viewModel.isExpertModeEnabled();
    }

    public void setExpertModeEnabled(boolean expertModeEnabled) {
        viewModel.setExpertModeEnabled(expertModeEnabled);
    }

    public boolean isCreateMode() {
        return viewModel.isCreateMode();
    }

    public boolean hasUnsavedChanges() {
        return viewModel.getHasUnsavedChanges();
    }

    public void setUnsavedChanges(boolean hasUnsavedChanges) {
        viewModel.setHasUnsavedChanges(hasUnsavedChanges);
    }

    public boolean hasIgnoreListChanges() {
        return viewModel.getHasIgnoreListChanges();
    }

    public void setIgnoreListChanges(boolean mIgnoreListNeedsToUpdate) {
        viewModel.setHasIgnoreListChanges(mIgnoreListNeedsToUpdate);
    }

    private Dialog mDeleteDialog;
    private Dialog mDiscardDialog;

    private OnBackPressedCallback mBackPressedCallback = new OnBackPressedCallback(true) {
        @Override
        public void handleOnBackPressed() {
            if (viewModel != null && viewModel.isSaving()) {
                return;
            }
            if (hasUnsavedChanges()) {
                showDiscardDialog();
            } else {
                // Let default behavior handle it
                setEnabled(false);
                getOnBackPressedDispatcher().onBackPressed();
            }
        }
    };

    private final TextWatcher mTextWatcher = new TextWatcherAdapter() {
        @Override
        public void afterTextChanged(Editable s) {
            final var mFolder = getFolder();
            mFolder.label = mLabelView.getText().toString().trim();
            mFolder.id = mIdView.getText().toString();

            // Loop through devices the folder is shared to and update encryptionPassword property.
            for (int i = 0; i < mDevicesContainer.getChildCount(); i++) {
                if (mDevicesContainer.getChildAt(i) instanceof TextView) {
                    continue;
                }
                LinearLayout deviceView = (LinearLayout) mDevicesContainer.getChildAt(i);

                SwitchCompat switchView = (SwitchCompat) deviceView.getChildAt(0);
                SharedWithDevice device = mFolder.getDevice(((SharedWithDevice) switchView.getTag()).deviceID);
                if (device != null) {
                    EditText encryptPassView = (EditText) deviceView.getChildAt(1);
                    String newEncryptionPassword = encryptPassView.getText().toString();
                    if (!device.encryptionPassword.equals(newEncryptionPassword)) {
                        device.encryptionPassword = newEncryptionPassword;
                        setUnsavedChanges(true);
                    }
                }
            }

            // mPathView must not be handled here as it's handled by {@link onActivityResult}
            // mEditIgnoreListContent must not be handled here as it's written back when the dialog ends.
            setUnsavedChanges(true);
        }
    };

    private final TextWatcher mIgnoreListContentTextWatcher = new TextWatcherAdapter() {
        @Override
        public void afterTextChanged(Editable s) {
            setIgnoreListChanges(true);
            setUnsavedChanges(true);
        }
    };

    private FolderViewModel viewModel = null;

    private final CompoundButton.OnCheckedChangeListener mCheckedListener =
            new CompoundButton.OnCheckedChangeListener() {
                @Override
                public void onCheckedChanged(CompoundButton view, boolean isChecked) {
                    final var mFolder = getFolder();
                    int id = view.getId();
                    if (id == R.id.fileWatcher) {
                        mFolder.fsWatcherEnabled = isChecked;
                        setUnsavedChanges(true);
                    } else if (id == R.id.folderPause) {
                        mFolder.paused = isChecked;
                        setUnsavedChanges(true);
                    } else if (id == R.id.customSyncConditionsSwitch) {
                        mCustomSyncConditionsDescription.setEnabled(isChecked);
                        mCustomSyncConditionsDialog.setFocusable(isChecked);
                        mCustomSyncConditionsDialog.setEnabled(isChecked);
                        // This is needed to display the "discard changes dialog".
                        setUnsavedChanges(true);
                    } else if (id == R.id.device_toggle) {
                        SharedWithDevice device = (SharedWithDevice) view.getTag();

                        // Loop through devices the folder is shared to and show/hide encryptionPassword UI.
                        for (int i = 0; i < mDevicesContainer.getChildCount(); i++) {
                            LinearLayout deviceView = (LinearLayout) mDevicesContainer.getChildAt(i);
                            SwitchCompat switchView = (SwitchCompat) deviceView.getChildAt(0);
                            if (device == ((SharedWithDevice) switchView.getTag())) {
                                EditText encryptPassView = (EditText) deviceView.getChildAt(1);
                                encryptPassView.setVisibility(isChecked ? View.VISIBLE : View.GONE);
                                break;
                            }
                        }

                        if (isChecked) {
                            mFolder.addDevice(device);
                        } else {
                            mFolder.removeDevice(device.deviceID);
                        }
                        setUnsavedChanges(true);
                    } else if (id == R.id.runScriptSwitch) {
                        // Stored in pref.
                        setUnsavedChanges(true);
                    } else if (id == R.id.ignoreDelete) {
                        mFolder.ignoreDelete = isChecked;
                        setUnsavedChanges(true);
                    }
                }
            };

    public static Intent createIntent(Context context) {
        Intent intent = new Intent(context, FolderActivity.class);
        intent.putExtra(EXTRA_IS_CREATE, true);
        return intent;
    }

    @Override
    public void onCreate(Bundle savedInstanceState) {
        mConfig = new ConfigRouter(FolderActivity.this);

        super.onCreate(savedInstanceState);
        ((SyncthingApp) getApplication()).component().inject(this);

        final var isCreateMode = getIntent().getBooleanExtra(EXTRA_IS_CREATE, false);
        viewModel = new FolderViewModel(
                (resId, length) -> {
                    Toast.makeText(getApplicationContext(), resId, length).show();
                    return Unit.INSTANCE;
                },
                mPreferences,
                (Uri treeUri) -> DocumentFile.fromTreeUri(getApplicationContext(), treeUri),
                (DocumentFile parentFolder, String fileNameAndExtension, String content) -> {
                    FileUtils.safCreateFile(getApplicationContext(), parentFolder, fileNameAndExtension, content);
                    return Unit.INSTANCE;
                },
                isCreateMode,
                false,
                false,
                null,
                false,
                false
        );
        setContentView(R.layout.activity_folder);

        setTitle(isCreateMode() ? R.string.create_folder : R.string.edit_folder);

        setExpertModeEnabled(mPreferences.getBoolean(Constants.PREF_EXPERT_MODE, false));

        mLabelView = findViewById(R.id.label);
        mIdView = findViewById(R.id.id);
        mPathView = findViewById(R.id.directoryTextView);
        mSelectAdvancedDirectory = findViewById(R.id.selectAdvancedDirectory);
        mAccessExplanationView = findViewById(R.id.accessExplanationView);
        mFolderTypeTitleView = findViewById(R.id.folderTypeTitle);
        mFolderTypeView = findViewById(R.id.folderType);
        mFolderTypeDescriptionView = findViewById(R.id.folderTypeDescription);
        mFolderFileWatcher = findViewById(R.id.fileWatcher);
        mFolderPaused = findViewById(R.id.folderPause);
        mCustomSyncConditionsSwitch = findViewById(R.id.customSyncConditionsSwitch);
        mCustomSyncConditionsDescription = findViewById(R.id.customSyncConditionsDescription);
        mCustomSyncConditionsDialog = findViewById(R.id.customSyncConditionsDialog);
        mPullOrderContainer = findViewById(R.id.pullOrderContainer);
        mPullOrderTypeView = findViewById(R.id.pullOrderType);
        mPullOrderDescriptionView = findViewById(R.id.pullOrderDescription);
        mVersioningDescriptionView = findViewById(R.id.versioningDescription);
        mVersioningTypeView = findViewById(R.id.versioningType);
        mIgnoreDeleteContainer = findViewById(R.id.ignoreDeleteContainer);
        mRunScriptContainer = findViewById(R.id.runScriptContainer);
        mRunScriptSwitch = findViewById(R.id.runScriptSwitch);
        mIgnoreDelete = findViewById(R.id.ignoreDelete);
        mDevicesContainer = findViewById(R.id.devicesContainer);
        mEditIgnoreListTitle = findViewById(R.id.edit_ignore_list_title);
        mEditIgnoreListContent = findViewById(R.id.edit_ignore_list_content);
        mSavingOverlay = findViewById(R.id.savingOverlay);
        viewModel.observeSavingOverlay(this, isSaving -> {
            if (mSavingOverlay == null) return;
            mSavingOverlay.setVisibility(isSaving ? View.VISIBLE : View.GONE);
            invalidateOptionsMenu();
        });

        if (mSavingOverlay != null && mSavingOverlay.getBackground() != null) {
            mSavingOverlay.getBackground().mutate().setAlpha(210);
        }

        // Android 11 disallows selecting the "Downloads" and the emulated storage root directory.
        mSelectAdvancedDirectory.setVisibility(
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ? View.VISIBLE : View.GONE
        );
        mSelectAdvancedDirectory.setOnClickListener(view -> onSelectAdvancedDirectoryClick());

        mPathView.setOnClickListener(view -> onPathViewClick());
        mCustomSyncConditionsDialog.setOnClickListener(view -> onCustomSyncConditionsDialogClick());

        ViewGroup folderTypeContainer = findViewById(R.id.folderTypeContainer);
        folderTypeContainer.setOnClickListener(v -> showFolderTypeDialog());
        mPullOrderContainer.setOnClickListener(v -> showPullOrderDialog());
        findViewById(R.id.versioningContainer).setOnClickListener(v -> showVersioningDialog());

        if (savedInstanceState != null) {
            Log.d(TAG, "Retrieving state from savedInstanceState ...");
            setFolder(new Gson().fromJson(savedInstanceState.getString("mFolder"), Folder.class));
            setUnsavedChanges(savedInstanceState.getBoolean("mFolderNeedsToUpdate"));
            setIgnoreListChanges(savedInstanceState.getBoolean("mIgnoreListNeedsToUpdate"));
            setFolderUri(savedInstanceState.getParcelable("mFolderUri"));
            restoreDialogStates(savedInstanceState);
        } else {
            // Fresh init of the edit or create mode.
            if (isCreateMode()) {
                Log.d(TAG, "Initializing create mode ...");
                Intent intent = getIntent();
                setFolder(viewModel.initFolder(
                        intent.getStringExtra(EXTRA_FOLDER_ID),
                        intent.getStringExtra(EXTRA_FOLDER_LABEL),
                        intent.getBooleanExtra(EXTRA_RECEIVE_ENCRYPTED, false)
                ));
                setUnsavedChanges(true);
            } else {
                // Edit mode.
                String passedId = getIntent().getStringExtra(EXTRA_FOLDER_ID);
                Log.d(TAG, "Initializing edit mode: folder.id=" + passedId);
                // getApi() is unavailable (onCreate > onPostCreate > onServiceConnected)
                List<Folder> folders = mConfig.getFolders(null);
                Folder foundFolder = null;
                for (Folder currentFolder : folders) {
                    if (currentFolder.id.equals(passedId)) {
                        foundFolder = currentFolder;
                        break;
                    }
                }
                if (foundFolder == null) {
                    Log.w(TAG, "Folder not found in API update, maybe it was deleted?");
                    setResult(Activity.RESULT_CANCELED);
                    finish();
                    return;
                }
                mConfig.getFolderIgnoreList(null, foundFolder, this::onReceiveFolderIgnoreList);
                setFolder(foundFolder);
                setUnsavedChanges(false);
            }

            // If the extra is set, we should automatically share the current folder with the given device.
            if (getIntent().hasExtra(EXTRA_DEVICE_ID)) {
                SharedWithDevice device = new SharedWithDevice();
                device.deviceID = getIntent().getStringExtra(EXTRA_DEVICE_ID);
                getFolder().addDevice(device);
                setUnsavedChanges(true);
            }
        }

        if (isCreateMode()) {
            mEditIgnoreListTitle.setEnabled(false);
            mEditIgnoreListContent.setEnabled(false);
        } else {
            // Edit mode.
            mIdView.setFocusable(false);
            mIdView.setEnabled(false);
            mPathView.setFocusable(false);
            mPathView.setEnabled(false);
            mSelectAdvancedDirectory.setVisibility(View.GONE);
        }
        folderTypeContainer.setEnabled(!getFolder().type.equals(Constants.FOLDER_TYPE_RECEIVE_ENCRYPTED));
        checkWriteAndUpdateUI();
        updateViewsAndSetListeners();

        // Show expert options conditionally.
        mIgnoreDeleteContainer.setVisibility(isExpertModeEnabled() ? View.VISIBLE : View.GONE);
        mRunScriptContainer.setVisibility(isExpertModeEnabled() ? View.VISIBLE : View.GONE);

        // Open keyboard on label view in edit mode.
        mLabelView.requestFocus();

        // Register OnBackPressedCallback
        getOnBackPressedDispatcher().addCallback(this, mBackPressedCallback);
    }

    private void restoreDialogStates(Bundle savedInstanceState) {
        if (savedInstanceState.getBoolean(IS_SHOWING_DELETE_DIALOG)) {
            showDeleteDialog();
        } else if (savedInstanceState.getBoolean(IS_SHOW_DISCARD_DIALOG)) {
            showDiscardDialog();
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
        android.net.Uri externalFilesDirUri = FileUtils.getExternalFilesDirUri(FolderActivity.this, ExternalStorageDirType.INT_MEDIA);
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
            startActivityForResult(FolderPickerActivity.createIntent(this, getFolder().path, null),
                    FolderPickerActivity.DIRECTORY_REQUEST_CODE);
        }
    }

    /**
     * Open dialog if the user clicked on empty device list view.
     */
    private void showAddDeviceDialog() {
        startActivityForResult(DeviceActivity.createIntent(this), DeviceActivity.DEVICE_ADD_CODE);
    }

    /**
     * Invoked after user clicked on the {@link #mCustomSyncConditionsDialog} label.
     */
    private void onCustomSyncConditionsDialogClick() {
        final var folder = getFolder();
        startActivityForResult(
                SyncConditionsActivity.createIntent(
                        this, Constants.PREF_OBJECT_PREFIX_FOLDER + folder.id, folder.label
                ),
                0
        );
    }

    /**
     * Invoked after user clicked on the select advanced directory button.
     */
    private void onSelectAdvancedDirectoryClick() {
        final var folder = getFolder();
        startActivityForResult(FolderPickerActivity.createIntent(this, folder.path, null),
                FolderPickerActivity.DIRECTORY_REQUEST_CODE);
    }

    private void showFolderTypeDialog() {
        final var folder = getFolder();
        if (TextUtils.isEmpty(folder.path)) {
            Toast.makeText(this, R.string.folder_path_required, Toast.LENGTH_LONG)
                    .show();
            return;
        }
        if (!canWriteToPath()) {
            /**
             * Do not handle the click as the children in the folder type layout are disabled
             * and an explanation is already given on the UI why the only allowed folder type
             * is "sendonly".
             */
            Toast.makeText(this, R.string.folder_path_readonly, Toast.LENGTH_LONG)
                    .show();
            return;
        }
        // The user selected folder path is writeable, offer to choose from all available folder types.
        Intent intent = new Intent(this, FolderTypeDialogActivity.class);
        intent.putExtra(FolderTypeDialogActivity.EXTRA_FOLDER_TYPE, folder.type);
        startActivityForResult(intent, FOLDER_TYPE_DIALOG_REQUEST);
    }

    private void showPullOrderDialog() {
        final var folder = getFolder();
        Intent intent = new Intent(this, PullOrderDialogActivity.class);
        intent.putExtra(PullOrderDialogActivity.EXTRA_PULL_ORDER, folder.order);
        startActivityForResult(intent, PULL_ORDER_DIALOG_REQUEST);
    }

    private void showVersioningDialog() {
        Intent intent = new Intent(this, VersioningDialogActivity.class);
        intent.putExtras(getVersioningBundle());
        startActivityForResult(intent, FILE_VERSIONING_DIALOG_REQUEST);
    }

    private Bundle getVersioningBundle() {
        final var folder = getFolder();
        Bundle bundle = new Bundle();
        for (Map.Entry<String, String> entry : folder.versioning.params.entrySet()) {
            bundle.putString(entry.getKey(), entry.getValue());
        }

        if (TextUtils.isEmpty(folder.versioning.type)) {
            bundle.putString("type", "none");
        } else {
            bundle.putString("type", folder.versioning.type);
        }

        return bundle;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        if (viewModel != null) {
            viewModel.onDestroy();
        }
        SyncthingService syncthingService = getService();
        if (syncthingService != null) {
            syncthingService.getNotificationHandler().cancelConsentNotification(getIntent().getIntExtra(EXTRA_NOTIFICATION_ID, 0));
        }
        mLabelView.removeTextChangedListener(mTextWatcher);
        mIdView.removeTextChangedListener(mTextWatcher);
        mEditIgnoreListContent.removeTextChangedListener(mIgnoreListContentTextWatcher);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString("mFolder", new Gson().toJson(getFolder()));
        outState.putBoolean("mFolderNeedsToUpdate", hasUnsavedChanges());
        outState.putBoolean("mIgnoreListNeedsToUpdate", hasIgnoreListChanges());
        outState.putParcelable("mFolderUri", getFolderUri());

        outState.putBoolean(IS_SHOWING_DELETE_DIALOG, mDeleteDialog != null && mDeleteDialog.isShowing());
        Util.dismissDialogSafe(mDeleteDialog, this);

        outState.putBoolean(IS_SHOW_DISCARD_DIALOG, mDiscardDialog != null && mDiscardDialog.isShowing());
        Util.dismissDialogSafe(mDiscardDialog, this);
    }

    /**
     * Register for service state change events.
     */
    @Override
    public void onServiceConnected(ComponentName componentName, IBinder iBinder) {
        super.onServiceConnected(componentName, iBinder);
        SyncthingServiceBinder syncthingServiceBinder = (SyncthingServiceBinder) iBinder;
        SyncthingService syncthingService = (SyncthingService) syncthingServiceBinder.getService();
        syncthingService.getNotificationHandler().cancelConsentNotification(getIntent().getIntExtra(EXTRA_NOTIFICATION_ID, 0));
    }

    private void onReceiveFolderIgnoreList(FolderIgnoreList folderIgnoreList) {
        mEditIgnoreListContent.setMaxLines(Integer.MAX_VALUE);
        mEditIgnoreListContent.removeTextChangedListener(mIgnoreListContentTextWatcher);
        if (folderIgnoreList.ignore != null) {
            String ignoreList = TextUtils.join("\n", folderIgnoreList.ignore);
            mEditIgnoreListContent.setText(ignoreList);
        }
        mEditIgnoreListContent.addTextChangedListener(mIgnoreListContentTextWatcher);
    }

    private void updateViewsAndSetListeners() {
        final var folder = getFolder();
        mLabelView.removeTextChangedListener(mTextWatcher);
        mIdView.removeTextChangedListener(mTextWatcher);
        mFolderFileWatcher.setOnCheckedChangeListener(null);
        mFolderPaused.setOnCheckedChangeListener(null);
        mCustomSyncConditionsSwitch.setOnCheckedChangeListener(null);
        mIgnoreDelete.setOnCheckedChangeListener(null);
        mRunScriptSwitch.setOnCheckedChangeListener(null);

        // Update views
        mLabelView.setText(folder.label);
        mIdView.setText(folder.id);
        updateFolderTypeDescription();
        updatePullOrderDescription();
        updateVersioningDescription();
        mFolderFileWatcher.setChecked(folder.fsWatcherEnabled);
        mFolderPaused.setChecked(folder.paused);
        mIgnoreDelete.setChecked(folder.ignoreDelete);
        mRunScriptSwitch.setChecked(mPreferences.getBoolean(
                Constants.DYN_PREF_OBJECT_FOLDER_RUN_SCRIPT(folder.id), false
        ));
        findViewById(R.id.editIgnoresContainer).setVisibility(isCreateMode() ? View.GONE : View.VISIBLE);

        // Update views - custom sync conditions.
        mCustomSyncConditionsSwitch.setChecked(false);
        if (isCreateMode()) {
            findViewById(R.id.customSyncConditionsContainer).setVisibility(View.GONE);
        } else {
            mCustomSyncConditionsSwitch.setChecked(mPreferences.getBoolean(
                    Constants.DYN_PREF_OBJECT_CUSTOM_SYNC_CONDITIONS(Constants.PREF_OBJECT_PREFIX_FOLDER + folder.id), false
            ));
        }
        mCustomSyncConditionsSwitch.setEnabled(!isCreateMode());
        mCustomSyncConditionsDescription.setEnabled(mCustomSyncConditionsSwitch.isChecked());
        mCustomSyncConditionsDialog.setFocusable(mCustomSyncConditionsSwitch.isChecked());
        mCustomSyncConditionsDialog.setEnabled(mCustomSyncConditionsSwitch.isChecked());

        // Populate devicesList.
        RestApi restApi = getApi();
        List<Device> devicesList = mConfig.getDevices(restApi, false);
        mDevicesContainer.removeAllViews();
        if (devicesList.isEmpty()) {
            addEmptyDeviceListView();
        } else {
            for (Device device : devicesList) {
                addDeviceViewAndSetListener(device, getLayoutInflater());
            }
        }

        // Keep state updated
        mLabelView.addTextChangedListener(mTextWatcher);
        mIdView.addTextChangedListener(mTextWatcher);
        mFolderFileWatcher.setOnCheckedChangeListener(mCheckedListener);
        mFolderPaused.setOnCheckedChangeListener(mCheckedListener);
        mCustomSyncConditionsSwitch.setOnCheckedChangeListener(mCheckedListener);
        mIgnoreDelete.setOnCheckedChangeListener(mCheckedListener);
        mRunScriptSwitch.setOnCheckedChangeListener(mCheckedListener);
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
            showDeleteDialog();
            return true;
        } else if (itemId == android.R.id.home) {
            mBackPressedCallback.handleOnBackPressed();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void showDeleteDialog() {
        mDeleteDialog = new AlertDialog.Builder(this)
                .setMessage(R.string.remove_folder_confirm)
                .setPositiveButton(android.R.string.yes, (dialogInterface, i) -> {
                    mConfig.removeFolder(getApi(), getFolder().id);
                    if (getFolder().id.equals(Constants.syncthingCameraFolderId)) {
                        // Remove consent to "Syncthing Camera" feature.
                        SharedPreferences.Editor editor = mPreferences.edit();
                        editor.putBoolean(Constants.PREF_ENABLE_SYNCTHING_CAMERA, false);
                        editor.apply();
                    }
                    setUnsavedChanges(false);
                    finish();
                })
                .setNegativeButton(android.R.string.no, null)
                .create();
        mDeleteDialog.show();
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        final var folder = getFolder();
        if (resultCode == Activity.RESULT_OK && requestCode == CHOOSE_FOLDER_REQUEST) {
            // This result case only occurs on API level >= Build.VERSION_CODES.LOLLIPOP (21)
            setFolderUri(data.getData());
            if (getFolderUri() == null) {
                return;
            }
            // Get the folder path unix style, e.g. "/storage/0000-0000/DCIM"
            String targetPath = FileUtils.getAbsolutePathFromSAFUri(FolderActivity.this, getFolderUri());
            if (targetPath != null) {
                targetPath = Util.formatPath(targetPath);
            }
            if (targetPath == null || TextUtils.isEmpty(targetPath) || (targetPath.equals(File.separator))) {
                folder.path = "";
                setFolderUri(null);
                checkWriteAndUpdateUI();
                // Show message to the user suggesting to select a folder on internal or external storage.
                Toast.makeText(this, R.string.toast_invalid_folder_selected, Toast.LENGTH_LONG).show();
                return;
            }
            folder.path = FileUtils.cutTrailingSlash(targetPath);
            Log.v(TAG, "onActivityResult/CHOOSE_FOLDER_REQUEST: Got directory path '" + folder.path + "'");
            checkWriteAndUpdateUI();
            // Postpone sending the config changes using syncthing REST API.
            setUnsavedChanges(true);
        } else if (resultCode == Activity.RESULT_OK && requestCode == FolderPickerActivity.DIRECTORY_REQUEST_CODE) {
            folder.path = FileUtils.cutTrailingSlash(data.getStringExtra(FolderPickerActivity.EXTRA_RESULT_DIRECTORY));
            Log.v(TAG, "onActivityResult/DIRECTORY_REQUEST_CODE: Got directory path '" + folder.path + "'");
            checkWriteAndUpdateUI();
            // Postpone sending the config changes using syncthing REST API.
            setUnsavedChanges(true);
        } else if (resultCode == Activity.RESULT_OK && requestCode == FILE_VERSIONING_DIALOG_REQUEST) {
            updateVersioning(data.getExtras());
        } else if (resultCode == Activity.RESULT_OK && requestCode == FOLDER_TYPE_DIALOG_REQUEST) {
            String newFolderType = data.getStringExtra(FolderTypeDialogActivity.EXTRA_RESULT_FOLDER_TYPE);
            if (!isCreateMode() && newFolderType.equals(Constants.FOLDER_TYPE_RECEIVE_ENCRYPTED)) {
                // Disallow switching existing folder's type to receiveEncrypted.
                // SyncthingNative also does this. Posting a wrong config will result in http code 500.
                Toast.makeText(this, R.string.folder_type_switch_to_receive_encrypted_not_allowed, Toast.LENGTH_LONG).show();
                return;
            }
            folder.type = newFolderType;
            updateFolderTypeDescription();
            setUnsavedChanges(true);
        } else if (resultCode == Activity.RESULT_OK && requestCode == PULL_ORDER_DIALOG_REQUEST) {
            folder.order = data.getStringExtra(PullOrderDialogActivity.EXTRA_RESULT_PULL_ORDER);
            updatePullOrderDescription();
            setUnsavedChanges(true);
        } else if (resultCode == Activity.RESULT_OK && requestCode == DeviceActivity.DEVICE_ADD_CODE) {
            updateViewsAndSetListeners();
        }
    }

    /**
     * Prerequisite: mFolder.path must be non-empty
     */
    private void checkWriteAndUpdateUI() {
        final var folder = getFolder();
        mPathView.setText(folder.path);
        if (TextUtils.isEmpty(folder.path)) {
            return;
        }

        /**
         * Check if the permissions we have on that folder is readonly or readwrite.
         * Access level readonly: folder can only be configured "sendonly".
         * Access level readwrite: folder can be configured "sendonly" or "sendreceive".
         */
        setCanWriteToPath(Util.nativeBinaryCanWriteToPath(FolderActivity.this, folder.path));
        if (canWriteToPath()) {
            mAccessExplanationView.setText(R.string.folder_path_readwrite);
            mFolderTypeView.setEnabled(true);
            if (isCreateMode()) {
                /**
                 * Suggest folder type FOLDER_TYPE_SEND_RECEIVE for folders to be created
                 * because the user most probably intentionally chose a special folder like
                 * "[storage]/Android/data/com.nutomic.syncthingandroid/files"
                 * or enabled root mode thus having write access.
                 * Default from {@link #initFolder} was already set in {@link #onCreate}.
                 *      mFolder.type = Constants.FOLDER_TYPE_SEND_RECEIVE;
                 * We won't set it again here as this would cause user selection to be reset on
                 * screen rotation - as we don't know if we restored the activity or created
                 * a fresh one.
                 */
                updateFolderTypeDescription();
            } else {
                mEditIgnoreListTitle.setEnabled(true);
                mEditIgnoreListContent.setEnabled(true);
            }
        } else {
            // Force "sendonly" folder.
            mAccessExplanationView.setText(R.string.folder_path_readonly);
            mFolderTypeView.setEnabled(false);
            mEditIgnoreListTitle.setEnabled(false);
            mEditIgnoreListContent.setEnabled(false);
            folder.type = Constants.FOLDER_TYPE_SEND_ONLY;
            updateFolderTypeDescription();
        }
    }

    public String generateRandomFolderId() {
        char[] chars = "abcdefghijklmnopqrstuvwxyz0123456789".toCharArray();
        StringBuilder sb = new StringBuilder();
        Random random = new Random();
        for (int i = 0; i < 10; i++) {
            if (i == 5) {
                sb.append("-");
            }
            char c = chars[random.nextInt(chars.length)];
            sb.append(c);
        }
        return sb.toString();
    }

    private void addEmptyDeviceListView() {
        int height = (int) TypedValue.applyDimension(COMPLEX_UNIT_DIP, 48, getResources().getDisplayMetrics());
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(WRAP_CONTENT, height);
        int dividerInset = getResources().getDimensionPixelOffset(R.dimen.material_divider_inset);
        int contentInset = getResources().getDimensionPixelOffset(R.dimen.abc_action_bar_content_inset_material);
        setMarginStart(params, dividerInset);
        setMarginEnd(params, contentInset);
        TextView emptyView = new TextView(mDevicesContainer.getContext());
        emptyView.setGravity(CENTER_VERTICAL);
        emptyView.setText(R.string.devices_list_empty);
        mDevicesContainer.addView(emptyView, params);
        mDevicesContainer.setOnClickListener(view -> showAddDeviceDialog());
    }

    private void addDeviceViewAndSetListener(Device device, LayoutInflater inflater) {
        final var folder = getFolder();
        SharedWithDevice sharedWithDevice = new SharedWithDevice();
        sharedWithDevice.deviceID = device.deviceID;
        sharedWithDevice.introducedBy = device.introducedBy;

        inflater.inflate(R.layout.item_device_form, mDevicesContainer);
        LinearLayout deviceView = (LinearLayout) mDevicesContainer.getChildAt(mDevicesContainer.getChildCount() - 1);

        SwitchCompat switchView = (SwitchCompat) deviceView.getChildAt(0);
        switchView.setOnCheckedChangeListener(null);
        switchView.setChecked(folder.getDevice(device.deviceID) != null);
        switchView.setText(device.getDisplayName());
        switchView.setTag(sharedWithDevice);
        switchView.setOnCheckedChangeListener(mCheckedListener);

        EditText encryptPassView = (EditText) deviceView.getChildAt(1);
        encryptPassView.removeTextChangedListener(mTextWatcher);
        if (folder.getDevice(device.deviceID) != null) {
            encryptPassView.setText(folder.getDevice(device.deviceID).encryptionPassword);
        } else {
            encryptPassView.setVisibility(View.GONE);
        }
        encryptPassView.addTextChangedListener(mTextWatcher);
    }

    private void onSave() {
        viewModel.save(
                mRunScriptSwitch.isChecked(),
                () -> getFolderUri(),
                () -> {
                    LocalBroadcastManager localBroadcastManager = LocalBroadcastManager.getInstance(getApplication().getApplicationContext());
                    Intent intent = new Intent(ACTION_SYNC_TRIGGER_FIRED);
                    intent.putExtra(EXTRA_BEGIN_ACTIVE_TIME_WINDOW, true);
                    localBroadcastManager.sendBroadcast(intent);
                    return Unit.INSTANCE;
                },
                (resultCode) -> {
                    setResult(resultCode);
                    finish();
                    return Unit.INSTANCE;
                },
                mCustomSyncConditionsSwitch.isChecked(),
                () -> {
                    // Update ignore list.
                    String[] ignore = mEditIgnoreListContent.getText().toString().split("\n");
                    return Arrays.asList(ignore);
                },
                getApi(),
                mConfig
        );
    }

    private void showDiscardDialog() {
        mDiscardDialog = new AlertDialog.Builder(this)
                .setMessage(R.string.dialog_discard_changes)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    setResult(AppCompatActivity.RESULT_CANCELED);
                    finish();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        mDiscardDialog.show();
    }

    private void updateVersioning(Bundle arguments) {
        var folder = getFolder();
        if (folder == null) {
            Log.e(TAG, "updateVersioning: mFolder == null");
            return;
        }
        if (folder.versioning == null) {
            folder.versioning = new Folder.Versioning();
        }

        String type = arguments.getString("type");
        arguments.remove("type");

        if (type.equals("none")) {
            folder.versioning = new Folder.Versioning();
            folder.versioning.type = "";
        } else {
            for (String key : arguments.keySet()) {
                folder.versioning.params.put(key, arguments.getString(key));
            }
            folder.versioning.type = type;
        }
        updateVersioningDescription();
        setUnsavedChanges(true);
    }

    private void updateFolderTypeDescription() {
        var folder = getFolder();
        if (folder == null) {
            return;
        }

        switch (folder.type) {
            case Constants.FOLDER_TYPE_SEND_RECEIVE:
                setFolderTypeDescription(
                        getString(R.string.folder_type_sendreceive),
                        getString(R.string.folder_type_sendreceive_description),
                        R.drawable.baseline_folder_24
                );
                break;
            case Constants.FOLDER_TYPE_SEND_ONLY:
                setFolderTypeDescription(
                        getString(R.string.folder_type_sendonly),
                        getString(R.string.folder_type_sendonly_description),
                        R.drawable.baseline_upload_24
                );
                break;
            case Constants.FOLDER_TYPE_RECEIVE_ONLY:
                setFolderTypeDescription(
                        getString(R.string.folder_type_receiveonly),
                        getString(R.string.folder_type_receiveonly_description),
                        R.drawable.baseline_download_24
                );
                break;
            case Constants.FOLDER_TYPE_RECEIVE_ENCRYPTED:
                setFolderTypeDescription(
                        getString(R.string.folder_type_receive_encrypted),
                        getString(R.string.folder_type_receive_encrypted_description),
                        R.drawable.outline_lock_24
                );
                break;
        }

        // Disable "file pull order" option for sendOnly folders.
        mPullOrderContainer.setVisibility(isExpertModeEnabled() &&
                !folder.type.equals(Constants.FOLDER_TYPE_SEND_ONLY) ? View.VISIBLE : View.GONE);
    }

    private void setFolderTypeDescription(String type, String description, @DrawableRes int iconResId) {
        mFolderTypeView.setText(type);
        mFolderTypeDescriptionView.setText(description);
        mFolderTypeTitleView.setCompoundDrawablesRelativeWithIntrinsicBounds(iconResId, 0, 0, 0);
    }

    private void updatePullOrderDescription() {
        final var mFolder = getFolder();
        if (mFolder == null) {
            return;
        }

        if (TextUtils.isEmpty(mFolder.order)) {
            setPullOrderDescription(getString(R.string.pull_order_type_random),
                    getString(R.string.pull_order_type_random_description));
            return;
        }

        switch (mFolder.order) {
            case "random":
                setPullOrderDescription(getString(R.string.pull_order_type_random),
                        getString(R.string.pull_order_type_random_description));
                break;
            case "alphabetic":
                setPullOrderDescription(getString(R.string.pull_order_type_alphabetic),
                        getString(R.string.pull_order_type_alphabetic_description));
                break;
            case "smallestFirst":
                setPullOrderDescription(getString(R.string.pull_order_type_smallestFirst),
                        getString(R.string.pull_order_type_smallestFirst_description));
                break;
            case "largestFirst":
                setPullOrderDescription(getString(R.string.pull_order_type_largestFirst),
                        getString(R.string.pull_order_type_largestFirst_description));
                break;
            case "oldestFirst":
                setPullOrderDescription(getString(R.string.pull_order_type_oldestFirst),
                        getString(R.string.pull_order_type_oldestFirst_description));
                break;
            case "newestFirst":
                setPullOrderDescription(getString(R.string.pull_order_type_newestFirst),
                        getString(R.string.pull_order_type_newestFirst_description));
                break;
        }
    }

    private void setPullOrderDescription(String type, String description) {
        mPullOrderTypeView.setText(type);
        mPullOrderDescriptionView.setText(description);
    }

    private void updateVersioningDescription() {
        final var mFolder = getFolder();
        if (mFolder == null) {
            return;
        }

        if (TextUtils.isEmpty(mFolder.versioning.type)) {
            setVersioningDescription(getString(R.string.none), "");
            return;
        }

        switch (mFolder.versioning.type) {
            case "simple":
                setVersioningDescription(getString(R.string.type_simple),
                        getString(R.string.simple_versioning_info, mFolder.versioning.params.get("keep")));
                break;
            case "trashcan":
                setVersioningDescription(getString(R.string.type_trashcan),
                        getString(R.string.trashcan_versioning_info, mFolder.versioning.params.get("cleanoutDays")));
                break;
            case "staggered":
                int maxAge = (int) TimeUnit.SECONDS.toDays(Long.valueOf(mFolder.versioning.params.get("maxAge")));
                setVersioningDescription(getString(R.string.type_staggered),
                        getString(R.string.staggered_versioning_info, maxAge, mFolder.versioning.params.get("versionsPath")));
                break;
            case "external":
                setVersioningDescription(getString(R.string.type_external),
                        getString(R.string.external_versioning_info, mFolder.versioning.params.get("command")));
                break;
        }
    }

    private void setVersioningDescription(String type, String description) {
        mVersioningTypeView.setText(type);
        mVersioningDescriptionView.setText(description);
    }

}
