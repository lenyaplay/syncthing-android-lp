package com.nutomic.syncthingandroid.service;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.Handler;
import android.util.Log;

import androidx.annotation.Nullable;

import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.SyncthingApp;
import com.nutomic.syncthingandroid.http.SyncthingTrustManager;
import com.nutomic.syncthingandroid.http.retrofit.CustomRunConditionsApplier;
import com.nutomic.syncthingandroid.http.retrofit.IgnoredConfigRepository;
import com.nutomic.syncthingandroid.http.retrofit.SyncStatusRepository;
import com.nutomic.syncthingandroid.http.retrofit.SyncSummary;
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder;
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState;
import com.nutomic.syncthingandroid.http.retrofit.SyncthingStartupCoordinator;
import com.nutomic.syncthingandroid.http.retrofit.SystemRepository;
import com.nutomic.syncthingandroid.http.retrofit.VersioningCleanupManager;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.GuiConfigDto;
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource;
import com.nutomic.syncthingandroid.util.ConfigXml;
import com.nutomic.syncthingandroid.util.PermissionUtil;
import com.nutomic.syncthingandroid.util.Util;

import java.io.FileDescriptor;
import java.io.PrintWriter;
import java.net.URL;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import javax.inject.Inject;
import kotlinx.coroutines.Job;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;

/**
 * Holds the native syncthing instance and provides an API to access it.
 */
public class SyncthingService extends Service {

    private static final String TAG = "SyncthingService";
    private static final long SHUTDOWN_GRACEFUL_TIMEOUT_MS = 5_000L;
    private static final long SHUTDOWN_FORCE_KILL_TIMEOUT_MS = 2_000L;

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

    @FunctionalInterface
    private interface MaintenanceTask {
        boolean run();
    }

    /**
     * Runtime state is owned solely by {@link SyncthingClientHolder}.
     */
    private volatile @Nullable GuiConfigDto mStartupGui = null;
    private Thread mSyncthingRunnableThread = null;
    private Handler mHandler;

    private final SyncthingServiceBinder mBinder = new SyncthingServiceBinder(this);

    private @Nullable Job mStateObserverJob = null;
    private @Nullable SyncthingConnectionState mLastNotifiedConnectionState = null;
    private @Nullable Job mSyncSummaryJob = null;
    private int mLastOnlineDeviceCount = -1;
    private int mLastTotalSyncCompletion = -2;

    private @Nullable RunConditionMonitor mRunConditionMonitor = null;

    private @Nullable SyncthingRunnable mSyncthingRunnable = null;

    @Inject
    NotificationHandler mNotificationHandler;
    @Inject
    SharedPreferences mPreferences;
    @Inject
    SyncthingClientHolder mSyncthingClientHolder;
    @Inject
    MulticastLockController mMulticastLockController;
    @Inject
    LocalConfigDataSource mLocalConfigDataSource;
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
    SyncthingStartupCoordinator mStartupCoordinator;
    @Inject
    ConfigBackupManager mConfigBackupManager;
    @Inject
    HttpsCertificateManager mHttpsCertificateManager;

    private final Runnable mDeferredRestart = this::handleRestartAction;
    private final Runnable mDeferredResetDatabase = this::handleResetDatabaseAction;
    private final Runnable mDeferredResetDeltas = this::handleResetDeltasAction;
    private @Nullable Runnable mDeferredShutdown = null;

    private final ExecutorService mMaintenanceExecutor = Executors.newSingleThreadExecutor();
    private volatile boolean mDestroyed = false;
    private boolean mStoppingForConfigError = false;

    /**
     * Stores the result of the last should run decision received by OnShouldRunChangedListener.
     */
    private boolean mLastDeterminedShouldRun = false;

    /**
     * True if the user granted the storage permission.
     */
    private boolean mStoragePermissionGranted = false;

    /**
     * Starts the native binary.
     */
    @Override
    public void onCreate() {
        super.onCreate();
        ((SyncthingApp) getApplication()).component().inject(this);
        ENABLE_VERBOSE_LOG = AppPrefs.getPrefVerboseLog(mPreferences);
        LogV("onCreate");
        mHandler = new Handler();

        /**
         * If runtime permissions are revoked, android kills and restarts the service.
         * We need to recheck if we still have the storage permission.
         */
        mStoragePermissionGranted = PermissionUtil.haveStoragePermission(this);

        if (mNotificationHandler != null) {
            mNotificationHandler.setAppShutdownInProgress(false);
        }
        mSyncthingClientHolder.resetErrorIfStopped();
        mStoppingForConfigError = false;
        mLastNotifiedConnectionState = getConnectionState();
        mStateObserverJob = mSyncthingClientHolder.observeConnectionState(
            this::onConnectionStateChanged);
        mSyncthingClientHolder.setRestartHandler(() -> {
            mHandler.removeCallbacks(mDeferredRestart);
            mHandler.post(mDeferredRestart);
        });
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
             * the first decision is sent to {@link onShouldRunDecisionChanged}.
             */
            mRunConditionMonitor = new RunConditionMonitor(SyncthingService.this,
                this::onShouldRunDecisionChanged,
                this::applyCustomRunConditions);
        }
        mNotificationHandler.updatePersistentNotification(this);

        if (intent == null) {
            return START_STICKY;
        }

        if (ACTION_RESTART.equals(intent.getAction())) {
            handleRestartAction();
        } else if (ACTION_STOP.equals(intent.getAction())) {
            if (intent.getBooleanExtra(EXTRA_STOP_AFTER_CRASHED_NATIVE, false)) {
                /**
                 * We were requested to stop the service because the syncthing native binary
                 * crashed. Force immediate shutdown instead of deferring while STARTING.
                 */
                shutdownInternal(false, true, true);
            } else {
                // Graceful shutdown.
                if (mSyncthingClientHolder.isStarting() || mSyncthingClientHolder.isOnline()) {
                    shutdownInternal(false, false, true);
                }
            }
        } else if (ACTION_RESET_DATABASE.equals(intent.getAction())) {
            handleResetDatabaseAction();
        } else if (ACTION_RESET_DELTAS.equals(intent.getAction())) {
            handleResetDeltasAction();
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
            afterFreshServiceInstanceStart();
        }
        return START_STICKY;
    }

    private void handleRestartAction() {
        if (mSyncthingClientHolder.isMaintenance()) {
            return;
        }
        if (mSyncthingClientHolder.isOnline()
                || (mSyncthingClientHolder.isRestarting() && mSyncthingRunnable != null)) {
            shutdownInternal(true, false, false);
            launchStartupTask(SyncthingRunnable.Command.main);
        } else if (mSyncthingClientHolder.isStarting()) {
            Log.w(TAG, "Deferring ACTION_RESTART until State.STARTING is left");
            mHandler.removeCallbacks(mDeferredRestart);
            mHandler.postDelayed(mDeferredRestart, 1000);
        } else if (!mSyncthingClientHolder.isOffline()) {
            mSyncthingClientHolder.markOffline();
        }
    }

    /**
     * 1. Stop syncthing native if it's running.
     * 2. Reset the database, syncthing native will exit after performing the reset.
     * 3. Relaunch syncthing native if it was previously running.
     */
    private void handleResetDatabaseAction() {
        if (mSyncthingClientHolder.isMaintenance()) {
            return;
        }
        if (mSyncthingClientHolder.isStarting()) {
            Log.w(TAG, "Deferring ACTION_RESET_DATABASE until State.STARTING is left");
            mHandler.removeCallbacks(mDeferredResetDatabase);
            mHandler.postDelayed(mDeferredResetDatabase, 1000);
            return;
        }
        Log.i(TAG, "Invoking reset of database");
        if (!mSyncthingClientHolder.isOffline()) {
            // Shutdown synchronously.
            shutdownInternal(mLastDeterminedShouldRun, false, false);
        }
        boolean willRestart = false;
        mSyncthingClientHolder.markMaintenance();
        try {
            new SyncthingRunnable(this, SyncthingRunnable.Command.resetdatabase).run();
            if (mLastDeterminedShouldRun) {
                willRestart = true;
                mSyncthingClientHolder.markRestarting();
                launchStartupTask(SyncthingRunnable.Command.main);
            }
        } finally {
            if (!willRestart && !mSyncthingClientHolder.isError()) {
                mSyncthingClientHolder.markOffline();
            }
        }
    }

    /**
     * 1. Stop syncthing native if it's running.
     * 2. Reset delta index, syncthing native will NOT exit after performing the reset.
     * 3. If syncthing was previously NOT running:
     * 3.1  Schedule a shutdown of the native binary after it left State.STARTING (to
     * State.ACTIVE).
     *      This is the moment, when the reset delta index work was completed and Web UI
     *      came up.
     * 3.2  The shutdown gets deferred until State.ACTIVE was reached and then syncthing
     * native will
     *      be shutdown synchronously.
     */
    private void handleResetDeltasAction() {
        if (mSyncthingClientHolder.isMaintenance()) {
            return;
        }
        if (mSyncthingClientHolder.isStarting()) {
            Log.w(TAG, "Deferring ACTION_RESET_DELTAS until State.STARTING is left");
            mHandler.removeCallbacks(mDeferredResetDeltas);
            mHandler.postDelayed(mDeferredResetDeltas, 1000);
            return;
        }
        Log.i(TAG, "Invoking reset of delta indexes");
        if (!mSyncthingClientHolder.isOffline()) {
            shutdownInternal(true, false, false);
        }
        launchStartupTask(SyncthingRunnable.Command.resetdeltas);
        if (!mLastDeterminedShouldRun) {
            shutdownInternal(false, false, true);
        }
    }

    /**
     * Event handler ot catch a fresh service startup right after the run condition evaluation
     * took place
     * and SyncthingNative may be starting in the background meanwhilst or non-present.
     */
    private void afterFreshServiceInstanceStart() {
        LogV("afterFreshServiceInstanceStart: Service started from scratch, SyncthingNative state is "
            + getConnectionState());
        if (getConnectionState() == SyncthingConnectionState.Offline.Disabled.INSTANCE) {
            // Read and parse the config from disk.
            try {
                mLocalConfigDataSource.prepareStartupConfigBlocking(null);
            } catch (ConfigXml.OpenConfigException e) {
                mNotificationHandler.showCrashedNotification(R.string.config_read_failed,
                    "afterFreshServiceInstanceStart:OpenConfigException");
                mSyncthingClientHolder.markError();
                stopSelf();
                return;
            }
        }
    }

    /**
     * After run conditions monitored by {@link RunConditionMonitor} changed and
     * it had an influence on the decision to run/terminate syncthing, this
     * function is called to notify this class to run/terminate the syncthing binary.
     */
    private void onShouldRunDecisionChanged(boolean newShouldRunDecision) {
        if (newShouldRunDecision != mLastDeterminedShouldRun) {
            Log.i(TAG,
                "shouldRun decision changed to " + newShouldRunDecision + " according to " +
                    "configured run conditions.");
            mLastDeterminedShouldRun = newShouldRunDecision;
            if (mSyncthingClientHolder.isMaintenance()) {
                return;
            }

            SyncthingConnectionState state = mSyncthingClientHolder.getConnectionState().getValue();
            // React to the shouldRun condition change.
            if (newShouldRunDecision) {
                // Start syncthing.
                if (state == SyncthingConnectionState.Offline.Disabled.INSTANCE
                        || (state == SyncthingConnectionState.Transitioning.Restarting.INSTANCE
                            && mSyncthingRunnable == null)) {
                    launchStartupTask(SyncthingRunnable.Command.main);
                }
            } else {
                // Stop syncthing.
                if (state instanceof SyncthingConnectionState.Offline) {
                    return;
                }
                shutdownInternal(false, false, true);
            }
        }
    }

    /**
     * After sync preconditions changed, apply per-object custom run conditions via
     * {@link CustomRunConditionsApplier}.
     *
     * <ul>
     *   <li>{@link State#ACTIVE} or {@link State#STARTING}: delegate asynchronously (REST PATCH
     *       when online, deferred until Online/Offline while transitioning so config.xml is never
     *       mutated under a starting binary).</li>
     *   <li>{@link State#DISABLED} or {@link State#INIT}: apply synchronously to config.xml before
     *       {@link #launchStartupTask} starts the native binary.</li>
     * </ul>
     */
    private void applyCustomRunConditions(RunConditionMonitor runConditionMonitor) {
        if (mDestroyed || mSyncthingClientHolder.isMaintenance()) {
            return;
        }
        SyncthingConnectionState state = mSyncthingClientHolder.getConnectionState().getValue();
        if (state instanceof SyncthingConnectionState.Online
                || state == SyncthingConnectionState.Transitioning.Starting.INSTANCE) {
            mCustomRunConditionsApplier.applyAsync(runConditionMonitor::checkObjectSyncConditions);
            return;
        }
        if (state != SyncthingConnectionState.Offline.Disabled.INSTANCE
                && state != SyncthingConnectionState.Transitioning.Restarting.INSTANCE) {
            return;
        }

        Throwable error = mCustomRunConditionsApplier.applyOfflineForStoppedBinaryBlockingOrError(
            runConditionMonitor::checkObjectSyncConditions);
        if (error instanceof ConfigXml.OpenConfigException) {
            mNotificationHandler.showCrashedNotification(R.string.config_read_failed,
                "applyCustomRunConditions:OpenConfigException");
            mSyncthingClientHolder.markError();
            stopSelf();
        } else if (error != null) {
            Log.w(TAG, "applyCustomRunConditions: Failed to apply offline", error);
        }
    }

    /**
     * Prepares to launch the syncthing binary.
     */
    private void launchStartupTask(SyncthingRunnable.Command srCommand) {
        SyncthingConnectionState state = mSyncthingClientHolder.getConnectionState().getValue();
        if (state != SyncthingConnectionState.Offline.Disabled.INSTANCE
                && state != SyncthingConnectionState.Transitioning.Restarting.INSTANCE) {
            Log.e(TAG, "launchStartupTask: Wrong state " + state + " detected. Cancelling.");
            return;
        }

        // Transition out of Offline under ConfigXml.FILE_LOCK so an in-flight offline config
        // write cannot race startup and overwrite config.xml underneath the starting binary.
        final GuiConfigDto startupGui;
        try {
            startupGui = mLocalConfigDataSource.prepareStartupConfigBlocking(
                mSyncthingClientHolder::markStarting);
        } catch (ConfigXml.OpenConfigException e) {
            mNotificationHandler.showCrashedNotification(R.string.config_read_failed,
                "launchStartupTask:OpenConfigException");
            mStoppingForConfigError = true;
            mSyncthingClientHolder.markError();
            stopSelf();
            return;
        } catch (RuntimeException e) {
            mStartupGui = null;
            mSyncthingClientHolder.markOffline();
            throw e;
        }

        /**
         * Check if an old syncthing instance is still running.
         * This happens after an in-place app upgrade. If so, end it.
         */
        Util.killProcess(Constants.FILENAME_SYNCTHING_BINARY);

        // Check if the SyncthingNative's configured webgui port is allocated by another app or
        // process.
        int webGuiTcpPort = startupGui.getBindPort();
        Boolean isWebUIPortListening = Util.isTcpPortListening(webGuiTcpPort);
        if (isWebUIPortListening) {
            // We shouldn't start SyncthingNative as we would wait forever for life signs on the
            // configured port. (ANR)
            Log.e(TAG,
                "launchStartupTask: WebUI tcp port " + Integer.toString(webGuiTcpPort) + " " +
                    "unavailable. Second instance?");
            mNotificationHandler.showCrashedNotification(R.string.webui_tcp_port_unavailable,
                Integer.toString(webGuiTcpPort));
            mSyncthingClientHolder.markError();
            return;
        }

        // Check mSyncthingRunnable lifecycle and create singleton.
        if (mSyncthingRunnable != null || mSyncthingRunnableThread != null) {
            Log.e(TAG, "onStartupTaskCompleteListener: Syncthing binary lifecycle violated");
            mSyncthingClientHolder.markError();
            return;
        }

        final URL webGuiUrl;
        final String apiKey = startupGui.getApiKey();
        try {
            webGuiUrl = startupGui.buildWebGuiUrl();
        } catch (RuntimeException e) {
            mStartupGui = null;
            mSyncthingClientHolder.markOffline();
            throw e;
        }

        mStartupGui = startupGui;

        Log.i(TAG, "Web GUI will be available at " + webGuiUrl);

        mSyncthingRunnable = new SyncthingRunnable(this, srCommand);

        // Start the syncthing binary in a separate thread.
        Thread.UncaughtExceptionHandler syncthingRunnableThreadExceptionHandler =
            (syncthingRunnableThread, ex) -> {
                Log.e(TAG,
                    "mSyncthingRunnableThread: Uncaught exception " +
                        "[ExecutableNotFoundException]",
                    ex);
                mNotificationHandler.showCrashedNotification(R.string.executable_not_found,
                    Constants.FILENAME_SYNCTHING_BINARY);
                mHandler.post(() -> shutdownInternal(false, true, true));
            };
        mSyncthingRunnableThread = new Thread(mSyncthingRunnable);
        mSyncthingRunnableThread.setUncaughtExceptionHandler(syncthingRunnableThreadExceptionHandler);
        mSyncthingRunnableThread.start();

        // Wait for the local Syncthing REST API to come online using a disposable probe handle
        // before publishing SyncthingConnectionState.Online (exposing Online early lets GUI
        // patches kill the old listener port mid-init and strand the service in STARTING).
        TlsConfig tlsConfig = createTlsConfig(this);
        mStartupCoordinator.startStartup(
            webGuiUrl,
            apiKey,
            tlsConfig.sslContext.getSocketFactory(),
            tlsConfig.trustManager,
            this::onApiAvailable
        );
    }

    private static final class TlsConfig {
        final SSLContext sslContext;
        final SyncthingTrustManager trustManager;

        TlsConfig(SSLContext sslContext, SyncthingTrustManager trustManager) {
            this.sslContext = sslContext;
            this.trustManager = trustManager;
        }
    }

    private TlsConfig createTlsConfig(Context context) {
        try {
            var sslContext = SSLContext.getInstance("TLS");
            var httpsCertPath = Constants.getHttpsCertFile(context);
            var trustManager = new SyncthingTrustManager(httpsCertPath);
            sslContext.init(null, new TrustManager[]{trustManager}, new SecureRandom());
            return new TlsConfig(sslContext, trustManager);
        } catch (NoSuchAlgorithmException e) {
            Log.e(TAG, "TLS algorithm is not supported on this device", e);
            throw new RuntimeException("TLS algorithm unavailable", e);
        } catch (KeyManagementException e) {
            Log.e(TAG,
                "Failed to initialize SSLContext with SyncthingTrustManager (cert=" + Constants.getHttpsCertFile(
                    context) + ")",
                e);
            throw new RuntimeException("Invalid SSL key/trust configuration", e);
        }
    }

    private void configureClientHolder(Context context, URL url, String apiKey) {
        TlsConfig tlsConfig = createTlsConfig(context);
        mSyncthingClientHolder.reconfigure(url,
            apiKey,
            tlsConfig.sslContext.getSocketFactory(),
            tlsConfig.trustManager);
        LogV("SyncthingClientHolder configured for url=" + url);
    }

    /**
     * Called when {@link SyncthingStartupCoordinator} finishes probing `/rest/system/version` and
     * `/rest/system/status`.
     */
    private void onApiAvailable(String localDeviceId, String version) {
        if (!mSyncthingClientHolder.isStarting() || mStartupGui == null) {
            Log.e(TAG,
                "onApiAvailable: Wrong state " + mSyncthingClientHolder.getConnectionState().getValue()
                    + " detected. Cancelling callback.");
            return;
        }
        final GuiConfigDto startupGui = mStartupGui;
        configureClientHolder(this, startupGui.buildWebGuiUrl(), startupGui.getApiKey());

        mStartupCoordinator.syncConfigOnOnline(localDeviceId, version, false);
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
            // If the storage permission got revoked, we did not start the binary and
            // are in State.INIT requiring an immediate shutdown of this service class.
            Log.i(TAG, "Shutting down syncthing binary due to missing storage permission.");
        }
        mMaintenanceExecutor.shutdown();
        mSyncthingClientHolder.setRestartHandler(null);
        mHandler.removeCallbacks(mDeferredRestart);
        mHandler.removeCallbacks(mDeferredResetDatabase);
        mHandler.removeCallbacks(mDeferredResetDeltas);
        if (mDeferredShutdown != null) {
            mHandler.removeCallbacks(mDeferredShutdown);
            mDeferredShutdown = null;
        }
        // If maintenance (e.g. importConfig) is still extracting on mMaintenanceExecutor, keep
        // connectionState Transitioning so repositories cannot read/write config.xml underneath
        // it; runWithSyncthingStopped's finally block will call markOffline().
        boolean maintenanceInProgress = mSyncthingClientHolder.isMaintenance();
        shutdownInternal(false, true, !maintenanceInProgress);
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
     * Stop SyncthingNative and all helpers like event processor and api handler.
     * Performs a synchronous shutdown of the native binary.
     */
    private void shutdownInternal(boolean keepRestarting, boolean force, boolean markOffline) {
        if (!force && mSyncthingClientHolder.isStarting()) {
            Log.w(TAG, "Deferring shutdown until State.STARTING was left");
            if (mDeferredShutdown != null) {
                mHandler.removeCallbacks(mDeferredShutdown);
            }
            mDeferredShutdown = () -> {
                mDeferredShutdown = null;
                shutdownInternal(keepRestarting, false, markOffline);
            };
            mHandler.postDelayed(mDeferredShutdown, 1000);
            return;
        }

        if (mDeferredShutdown != null) {
            mHandler.removeCallbacks(mDeferredShutdown);
            mDeferredShutdown = null;
        }

        boolean startupInProgress = mStartupCoordinator.isStartupInProgress();
        mStartupCoordinator.cancel();
        mStartupGui = null;

        if (keepRestarting) {
            mSyncthingClientHolder.markRestarting();
        } else if (mSyncthingRunnable != null || mSyncthingClientHolder.isOnline() || startupInProgress) {
            mSyncthingClientHolder.markStopping();
        }

        if (mNotificationHandler != null) {
            mNotificationHandler.cancelRestartNotification();
        }

        if (mSyncthingRunnable != null) {
            mSyncthingRunnable.stopProcess();
            if (mSyncthingRunnableThread != null) {
                LogV("Waiting for mSyncthingRunnableThread to finish after stopProcess() ...");
                try {
                    mSyncthingRunnableThread.join(SHUTDOWN_GRACEFUL_TIMEOUT_MS);
                    if (mSyncthingRunnableThread.isAlive()) {
                        Log.w(TAG,
                            "Syncthing did not exit within " + SHUTDOWN_GRACEFUL_TIMEOUT_MS
                                + "ms; force killing.");
                        mSyncthingRunnable.forceKillProcess();
                        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) {
                            // Process.destroyForcibly() requires API 26+; escalate via shell SIGKILL.
                            Util.forceKillProcess(Constants.FILENAME_SYNCTHING_BINARY);
                        }
                        mSyncthingRunnableThread.join(SHUTDOWN_FORCE_KILL_TIMEOUT_MS);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    Log.w(TAG, "mSyncthingRunnableThread InterruptedException");
                }
                Log.d(TAG, "Finished mSyncthingRunnableThread.");
                mSyncthingRunnableThread = null;
            }
            mSyncthingRunnable = null;
        }

        if (markOffline && !keepRestarting) {
            mSyncthingClientHolder.markOffline();
        }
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

    private void runWithSyncthingStopped(MaintenanceTask ioTask,
                                         boolean reevaluateRunConditions,
                                         OnConfigTransferListener listener) {
        mHandler.post(() -> {
            if (mDestroyed
                    || mSyncthingClientHolder.isMaintenance()
                    || mSyncthingClientHolder.isStarting()) {
                Log.w(TAG, "runWithSyncthingStopped: Busy or starting, aborting");
                listener.onResult(false);
                return;
            }
            if (!mSyncthingClientHolder.isOffline()) {
                shutdownInternal(mLastDeterminedShouldRun, false, false);
            }
            mSyncthingClientHolder.markMaintenance();

            try {
                mMaintenanceExecutor.execute(() -> {
                    boolean success = false;
                    try {
                        success = ioTask.run();
                    } finally {
                        final boolean result = success;
                        mHandler.post(() -> {
                            if (!mDestroyed && reevaluateRunConditions) {
                                evaluateRunConditions();
                            }
                            if (!mDestroyed) {
                                if (reevaluateRunConditions && mLastDeterminedShouldRun && mRunConditionMonitor != null) {
                                    Throwable error = mCustomRunConditionsApplier
                                        .applyOfflineForStoppedBinaryBlockingOrError(
                                            mRunConditionMonitor::checkObjectSyncConditions);
                                    if (error instanceof ConfigXml.OpenConfigException) {
                                        mNotificationHandler.showCrashedNotification(
                                            R.string.config_read_failed,
                                            "runWithSyncthingStopped:OpenConfigException");
                                        mSyncthingClientHolder.markError();
                                        stopSelf();
                                        listener.onResult(result);
                                        return;
                                    } else if (error != null) {
                                        Log.w(TAG,
                                            "runWithSyncthingStopped: Failed to apply custom run conditions",
                                            error);
                                    }
                                }
                                if (mLastDeterminedShouldRun) {
                                    mSyncthingClientHolder.markRestarting();
                                    launchStartupTask(SyncthingRunnable.Command.main);
                                } else {
                                    mSyncthingClientHolder.markOffline();
                                }
                            } else {
                                // Service was destroyed while maintenance was running; safe now
                                // to exit Transitioning.
                                mSyncthingClientHolder.markOffline();
                            }
                            listener.onResult(result);
                        });
                    }
                });
            } catch (RejectedExecutionException e) {
                mSyncthingClientHolder.markOffline();
                listener.onResult(false);
            }
        });
    }

    public void exportConfig(OnConfigTransferListener listener) {
        runWithSyncthingStopped(mConfigBackupManager::exportConfigFiles, false, listener);
    }

    public void importConfig(OnConfigTransferListener listener) {
        // Precheck zip file I/O on background executor before stopping the native binary.
        try {
            mMaintenanceExecutor.execute(() -> {
                ConfigBackupManager.ValidatedBackup validated =
                    mConfigBackupManager.validateBackupZip();
                if (validated == null) {
                    mHandler.post(() -> listener.onResult(false));
                    return;
                }
                runWithSyncthingStopped(
                    () -> mConfigBackupManager.extractImportedConfig(validated),
                    true,
                    listener);
            });
        } catch (RejectedExecutionException e) {
            mHandler.post(() -> listener.onResult(false));
        }
    }

    private final HttpsCertificateManager.ProcessHost mHttpsCertProcessHost =
        new HttpsCertificateManager.ProcessHost() {
            @Override
            public boolean isDestroyed() {
                return mDestroyed;
            }

            @Override
            public boolean isStoppingForConfigError() {
                return mStoppingForConfigError;
            }

            @Override
            public boolean getShouldRun() {
                return mLastDeterminedShouldRun;
            }

            @Override
            public void stopBinary(boolean keepRestarting, boolean force, boolean markOffline) {
                shutdownInternal(keepRestarting, force, markOffline);
            }

            @Override
            public void startBinary() {
                launchStartupTask(SyncthingRunnable.Command.main);
            }
        };

    public void replaceHttpsCertificate(byte[] certPem,
                                        byte[] keyPem,
                                        OnHttpsCertReplaceResultListener listener) {
        mHttpsCertificateManager.replaceHttpsCertificate(
            certPem,
            keyPem,
            mHttpsCertProcessHost,
            listener);
    }

    public void resetHttpsCertificate(OnHttpsCertReplaceResultListener listener) {
        mHttpsCertificateManager.resetHttpsCertificate(mHttpsCertProcessHost, listener);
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
        writer.println("st.shouldRun=" + mLastDeterminedShouldRun);
        writer.println("st.apiOnline=" + mSyncthingClientHolder.isOnline());
        writer.println("st.reason=" + getRunDecisionExplanation().replace("\n", " | "));
    }
}
