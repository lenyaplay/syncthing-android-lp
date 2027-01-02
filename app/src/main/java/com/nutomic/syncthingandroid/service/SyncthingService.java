package com.nutomic.syncthingandroid.service;

import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.util.Log;

import androidx.annotation.Nullable;

import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.SyncthingApp;
import com.nutomic.syncthingandroid.http.retrofit.CustomRunConditionsApplier;
import com.nutomic.syncthingandroid.http.retrofit.IgnoredConfigRepository;
import com.nutomic.syncthingandroid.http.retrofit.ObjectSyncConditionChecker;
import com.nutomic.syncthingandroid.http.retrofit.SyncStatusRepository;
import com.nutomic.syncthingandroid.http.retrofit.SyncSummary;
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder;
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState;
import com.nutomic.syncthingandroid.http.retrofit.SystemRepository;
import com.nutomic.syncthingandroid.http.retrofit.VersioningCleanupManager;
import com.nutomic.syncthingandroid.util.PermissionUtil;

import java.io.FileDescriptor;
import java.io.PrintWriter;

import javax.inject.Inject;
import kotlinx.coroutines.Job;

/**
 * Android Service wrapper that delegates native Syncthing lifecycle management to
 * {@link SyncthingProcessController}.
 */
public class SyncthingService extends Service {

    private static final String TAG = "SyncthingService";

    private Boolean ENABLE_VERBOSE_LOG = false;

    /**
     * Intent action to perform a Syncthing restart.
     */
    public static final String ACTION_RESTART = ".SyncthingService.RESTART";

    /**
     * Intent action to perform a Syncthing stop.
     */
    public static final String ACTION_STOP = ".SyncthingService.STOP";

    /**
     * Intent action to reset Syncthing's database.
     */
    public static final String ACTION_RESET_DATABASE = ".SyncthingService.RESET_DATABASE";

    /**
     * Intent action to reset Syncthing's delta indexes.
     */
    public static final String ACTION_RESET_DELTAS = ".SyncthingService.RESET_DELTAS";

    public static final String ACTION_REFRESH_NETWORK_INFO = ".SyncthingService" +
        ".REFRESH_NETWORK_INFO";

    /**
     * Intent action to permanently ignore a device connection request.
     */
    public static final String ACTION_IGNORE_DEVICE = ".SyncthingService.IGNORE_DEVICE";

    /**
     * Intent action to permanently ignore a folder share request.
     */
    public static final String ACTION_IGNORE_FOLDER = ".SyncthingService.IGNORE_FOLDER";

    /**
     * Intent action to override folder changes.
     */
    public static final String ACTION_OVERRIDE_CHANGES = ".SyncthingService.OVERRIDE_CHANGES";

    /**
     * Intent action to revert local folder changes.
     */
    public static final String ACTION_REVERT_LOCAL_CHANGES = ".SyncthingService" +
        ".REVERT_LOCAL_CHANGES";

    /**
     * Extra used together with ACTION_IGNORE_DEVICE, ACTION_IGNORE_FOLDER.
     */
    public static final String EXTRA_NOTIFICATION_TAG = ".SyncthingService.EXTRA_NOTIFICATION_TAG";

    /**
     * Extra used together with ACTION_IGNORE_DEVICE
     */
    public static final String EXTRA_DEVICE_ID = ".SyncthingService.EXTRA_DEVICE_ID";

    /**
     * Extra used together with ACTION_IGNORE_DEVICE
     */
    public static final String EXTRA_DEVICE_ADDRESS = ".SyncthingService.EXTRA_DEVICE_ADDRESS";

    /**
     * Extra used together with ACTION_IGNORE_DEVICE
     */
    public static final String EXTRA_DEVICE_NAME = ".SyncthingService.EXTRA_DEVICE_NAME";

    /**
     * Extra used together with ACTION_IGNORE_FOLDER
     */
    public static final String EXTRA_FOLDER_ID = ".SyncthingService.EXTRA_FOLDER_ID";

    /**
     * Extra used together with ACTION_IGNORE_FOLDER
     */
    public static final String EXTRA_FOLDER_LABEL = ".SyncthingService.EXTRA_FOLDER_LABEL";

    /**
     * Extra used together with ACTION_STOP.
     */
    public static final String EXTRA_STOP_AFTER_CRASHED_NATIVE = ".SyncthingService" +
        ".EXTRA_STOP_AFTER_CRASHED_NATIVE";

    public interface OnConfigTransferListener {
        void onResult(boolean success);
    }

    private final SyncthingServiceBinder mBinder = new SyncthingServiceBinder(this);

    private @Nullable Job mStateObserverJob = null;
    private @Nullable SyncthingConnectionState mLastNotifiedConnectionState = null;
    private @Nullable Job mSyncSummaryJob = null;
    private int mLastOnlineDeviceCount = -1;
    private int mLastTotalSyncCompletion = -2;

    private @Nullable RunConditionMonitor mRunConditionMonitor = null;

    @Inject
    NotificationHandler mNotificationHandler;
    @Inject
    SharedPreferences mPreferences;
    @Inject
    SyncthingClientHolder mSyncthingClientHolder;
    @Inject
    MulticastLockController mMulticastLockController;
    @Inject
    IgnoredConfigRepository mIgnoredConfigRepository;
    @Inject
    CustomRunConditionsApplier mCustomRunConditionsApplier;
    @Inject
    VersioningCleanupManager mVersioningCleanupManager;
    @Inject
    SyncStatusRepository mSyncStatusRepository;
    @Inject
    SystemRepository mSystemRepository;
    @Inject
    SyncthingProcessController mProcessController;
    @Inject
    HttpsCertificateManager mHttpsCertificateManager;

    private volatile boolean mDestroyed = false;

    /**
     * True if the user granted the storage permission.
     */
    private boolean mStoragePermissionGranted = false;

    private final SyncthingProcessController.ServiceHost mServiceHost =
        new SyncthingProcessController.ServiceHost() {
            @Override
            public void requestStopSelf() {
                stopSelf();
            }

            @Override
            public void reevaluateRunConditions() {
                evaluateRunConditions();
            }

            @Override
            public @Nullable ObjectSyncConditionChecker getObjectSyncConditionChecker() {
                return mRunConditionMonitor != null
                    ? mRunConditionMonitor::checkObjectSyncConditions
                    : null;
            }
        };

    /**
     * Starts the service and attaches it to {@link SyncthingProcessController}.
     */
    @Override
    public void onCreate() {
        super.onCreate();
        ((SyncthingApp) getApplication()).component().inject(this);
        ENABLE_VERBOSE_LOG = AppPrefs.getPrefVerboseLog(mPreferences);
        LogV("onCreate");

        /**
         * If runtime permissions are revoked, android kills and restarts the service.
         * We need to recheck if we still have the storage permission.
         */
        mStoragePermissionGranted = PermissionUtil.haveStoragePermission(this);

        if (mNotificationHandler != null) {
            mNotificationHandler.setAppShutdownInProgress(false);
        }
        mSyncthingClientHolder.resetErrorIfStopped();
        mProcessController.attach(mServiceHost);
        mLastNotifiedConnectionState = getConnectionState();
        mStateObserverJob = mSyncthingClientHolder.observeConnectionState(
            this::onConnectionStateChanged);
        mSyncSummaryJob = mSyncStatusRepository.observeSyncSummary(summary -> {
            if (mDestroyed || !mSyncthingClientHolder.isOnline() || mNotificationHandler == null) {
                return;
            }
            int onlineDeviceCount = summary.getOnlineDeviceCount();
            int totalSyncCompletion = summary.getTotalSyncCompletion();
            if (onlineDeviceCount == mLastOnlineDeviceCount
                    && totalSyncCompletion == mLastTotalSyncCompletion) {
                return;
            }
            mNotificationHandler.updatePersistentNotification(
                SyncthingService.this,
                summary);
            mLastOnlineDeviceCount = onlineDeviceCount;
            mLastTotalSyncCompletion = totalSyncCompletion;
        });
    }

    /**
     * Handles intent actions, e.g. {@link #ACTION_RESTART}
     */
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.d(TAG, "onStartCommand");
        if (!mStoragePermissionGranted) {
            Log.e(TAG, "User revoked storage permission. Stopping service.");
            if (mNotificationHandler != null) {
                mNotificationHandler.showStoragePermissionRevokedNotification();
            }
            mSyncthingClientHolder.markOffline();
            stopSelf();
            return START_NOT_STICKY;
        }

        // Run condition monitor is enabled.
        if (mRunConditionMonitor == null) {
            /**
             * Instantiate the run condition monitor on first onStartCommand and
             * enable callback on run condition change affecting the final decision to
             * run/terminate syncthing. After initial run conditions are collected
             * the first decision is sent to SyncthingProcessController.
             */
            mRunConditionMonitor = new RunConditionMonitor(
                SyncthingService.this,
                mProcessController::onShouldRunDecisionChanged,
                monitor -> mProcessController.applyCustomRunConditions(
                    monitor::checkObjectSyncConditions));
        }
        mNotificationHandler.updatePersistentNotification(this);

        if (intent == null) {
            return START_STICKY;
        }

        if (ACTION_RESTART.equals(intent.getAction())) {
            mProcessController.requestRestart();
        } else if (ACTION_STOP.equals(intent.getAction())) {
            boolean force = intent.getBooleanExtra(EXTRA_STOP_AFTER_CRASHED_NATIVE, false);
            mProcessController.requestStop(force);
        } else if (ACTION_RESET_DATABASE.equals(intent.getAction())) {
            mProcessController.requestResetDatabase();
        } else if (ACTION_RESET_DELTAS.equals(intent.getAction())) {
            mProcessController.requestResetDeltas();
        } else if (ACTION_REFRESH_NETWORK_INFO.equals(intent.getAction())) {
            if (mRunConditionMonitor != null) {
                mRunConditionMonitor.updateShouldRunDecision();
            }
        } else if (ACTION_IGNORE_DEVICE.equals(intent.getAction())) {
            String deviceId = intent.getStringExtra(EXTRA_DEVICE_ID);
            mIgnoredConfigRepository.ignoreDeviceAsync(
                deviceId,
                intent.getStringExtra(EXTRA_DEVICE_NAME),
                intent.getStringExtra(EXTRA_DEVICE_ADDRESS));
            String tag = intent.getStringExtra(EXTRA_NOTIFICATION_TAG);
            if (tag != null && !tag.isEmpty()) {
                mNotificationHandler.cancelConsentNotification(tag);
            } else {
                mNotificationHandler.cancelPendingDeviceNotification(deviceId);
            }
        } else if (ACTION_IGNORE_FOLDER.equals(intent.getAction())) {
            String deviceId = intent.getStringExtra(EXTRA_DEVICE_ID);
            String folderId = intent.getStringExtra(EXTRA_FOLDER_ID);
            mIgnoredConfigRepository.ignoreFolderAsync(
                deviceId,
                folderId,
                intent.getStringExtra(EXTRA_FOLDER_LABEL));
            String tag = intent.getStringExtra(EXTRA_NOTIFICATION_TAG);
            if (tag != null && !tag.isEmpty()) {
                mNotificationHandler.cancelConsentNotification(tag);
            } else {
                mNotificationHandler.cancelPendingFolderNotification(deviceId, folderId);
            }
        } else if (ACTION_OVERRIDE_CHANGES.equals(intent.getAction()) && mSyncthingClientHolder.isOnline()) {
            mSystemRepository.overrideFolderAsync(intent.getStringExtra(EXTRA_FOLDER_ID));
        } else if (ACTION_REVERT_LOCAL_CHANGES.equals(intent.getAction()) && mSyncthingClientHolder.isOnline()) {
            mSystemRepository.revertFolderAsync(intent.getStringExtra(EXTRA_FOLDER_ID));
        } else {
            mProcessController.afterFreshServiceInstanceStart();
        }
        return START_STICKY;
    }

    @Override
    public SyncthingServiceBinder onBind(Intent intent) {
        return mBinder;
    }

    /**
     * Stops the native binary.
     * Shuts down RunConditionMonitor instance.
     */
    @Override
    public void onDestroy() {
        Log.d(TAG, "onDestroy");
        mDestroyed = true;
        if (mRunConditionMonitor != null) {
            /**
             * Shut down the OnShouldRunChangedListener so we won't get interrupted by run
             * condition events that occur during shutdown.
             */
            mRunConditionMonitor.shutdown();
        }
        if (mCustomRunConditionsApplier != null) {
            mCustomRunConditionsApplier.clearPending();
        }
        if (mVersioningCleanupManager != null) {
            mVersioningCleanupManager.cancelPendingTimer();
        }
        if (mSyncSummaryJob != null) {
            mSyncSummaryJob.cancel(null);
            mSyncSummaryJob = null;
        }
        if (mNotificationHandler != null) {
            mNotificationHandler.setAppShutdownInProgress(true);
        }
        if (!mStoragePermissionGranted) {
            Log.i(TAG, "Shutting down syncthing binary due to missing storage permission.");
        }
        if (mProcessController != null) {
            mProcessController.detachAndShutdown(mServiceHost);
        }
        if (mNotificationHandler != null) {
            mNotificationHandler.updatePersistentNotification(this);
        }
        if (mHttpsCertificateManager != null) {
            mHttpsCertificateManager.cancelPending();
        }
        if (mStateObserverJob != null) {
            mStateObserverJob.cancel(null);
            mStateObserverJob = null;
        }
        super.onDestroy();
    }

    /**
     * Force re-evaluating run conditions immediately e.g. after
     * preferences were modified by {@link ../activities/SettingsActivity#onStop}.
     */
    public void evaluateRunConditions() {
        if (mRunConditionMonitor == null) {
            return;
        }
        Log.d(TAG, "Forced re-evaluating run conditions ...");
        mRunConditionMonitor.updateShouldRunDecision();
    }

    /**
     * Called on the main thread whenever {@link SyncthingClientHolder#getConnectionState()}
     * emits. Updates the persistent notification and resets cached summary counters when leaving
     * {@link SyncthingConnectionState.Online}.
     */
    private void onConnectionStateChanged(SyncthingConnectionState connectionState) {
        if (connectionState.equals(mLastNotifiedConnectionState)) {
            Log.d(TAG, "onConnectionStateChanged: Called with unchanged state " + connectionState);
            return;
        }
        Log.i(TAG, "onConnectionStateChanged: from " + mLastNotifiedConnectionState + " to " + connectionState);
        mLastNotifiedConnectionState = connectionState;
        if (!(connectionState instanceof SyncthingConnectionState.Online)) {
            mLastOnlineDeviceCount = -1;
            mLastTotalSyncCompletion = -2;
        }
        if (!mDestroyed && mNotificationHandler != null) {
            mNotificationHandler.updatePersistentNotification(this);
        }
    }

    public SyncthingConnectionState getConnectionState() {
        return mSyncthingClientHolder != null
            ? mSyncthingClientHolder.getConnectionState().getValue()
            : SyncthingConnectionState.Offline.Disabled.INSTANCE;
    }

    public SyncSummary getCurrentSyncSummary() {
        if (mSyncStatusRepository == null) {
            return new SyncSummary();
        }
        return mSyncStatusRepository.getSyncSummary().getValue();
    }

    public NotificationHandler getNotificationHandler() {
        return mNotificationHandler;
    }

    public String getRunDecisionExplanation() {
        if (mRunConditionMonitor != null) {
            return mRunConditionMonitor.getRunDecisionExplanation();
        }

        // mRunConditionMonitor == null
        return getResources().getString(R.string.reason_run_condition_monitor_not_instantiated);
    }

    public void exportConfig(OnConfigTransferListener listener) {
        mProcessController.exportConfig(listener);
    }

    public void importConfig(OnConfigTransferListener listener) {
        mProcessController.importConfig(listener);
    }

    public void replaceHttpsCertificate(byte[] certPem,
                                        byte[] keyPem,
                                        OnHttpsCertReplaceResultListener listener) {
        mHttpsCertificateManager.replaceHttpsCertificate(
            certPem,
            keyPem,
            mProcessController,
            listener);
    }

    public void resetHttpsCertificate(OnHttpsCertReplaceResultListener listener) {
        mHttpsCertificateManager.resetHttpsCertificate(mProcessController, listener);
    }

    private void LogV(String logMessage) {
        if (ENABLE_VERBOSE_LOG) {
            Log.v(TAG, logMessage);
        }
    }

    @Override
    protected void dump(FileDescriptor fd, PrintWriter writer, String[] args) {
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
            return;
        }
        writer.println("st.state=" + getConnectionState());
        writer.println("st.shouldRun=" + (mProcessController != null && mProcessController.getShouldRun()));
        writer.println("st.apiOnline=" + mSyncthingClientHolder.isOnline());
        writer.println("st.reason=" + getRunDecisionExplanation().replace("\n", " | "));
    }
}
