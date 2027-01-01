package com.nutomic.syncthingandroid.service;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.Environment;
import android.os.Handler;
import android.util.Log;

import androidx.annotation.Nullable;

import com.google.common.io.Files;
import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.SyncthingApp;
import com.nutomic.syncthingandroid.http.SyncthingTrustManager;
import com.nutomic.syncthingandroid.http.retrofit.CustomRunConditionsApplier;
import com.nutomic.syncthingandroid.http.retrofit.IgnoredConfigRepository;
import com.nutomic.syncthingandroid.http.retrofit.SyncStatusRepository;
import com.nutomic.syncthingandroid.http.retrofit.SyncSummary;
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder;
import com.nutomic.syncthingandroid.http.retrofit.SyncthingStartupCoordinator;
import com.nutomic.syncthingandroid.http.retrofit.SystemRepository;
import com.nutomic.syncthingandroid.http.retrofit.VersioningCleanupManager;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.FolderConfigDto;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.GuiConfigDto;
import com.nutomic.syncthingandroid.http.retrofit.data.local.LocalConfigDataSource;
import com.nutomic.syncthingandroid.util.CertificateValidator;
import com.nutomic.syncthingandroid.util.ConfigXml;
import com.nutomic.syncthingandroid.util.FileUtils;
import com.nutomic.syncthingandroid.util.PermissionUtil;
import com.nutomic.syncthingandroid.util.Util;

import net.lingala.zip4j.ZipFile;
import net.lingala.zip4j.exception.ZipException;
import net.lingala.zip4j.model.ZipParameters;
import net.lingala.zip4j.model.enums.AesKeyStrength;
import net.lingala.zip4j.model.enums.CompressionLevel;
import net.lingala.zip4j.model.enums.CompressionMethod;
import net.lingala.zip4j.model.enums.EncryptionMethod;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.PrintWriter;
import java.net.URL;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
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

    public interface OnServiceStateChangeListener {
        void onServiceStateChange(State currentState);
    }

    /**
     * Outcome of {@link #replaceHttpsCertificate} / {@link #resetHttpsCertificate}.
     */
    public enum HttpsCertReplaceResult {
        /**
         * The new certificate was applied and Syncthing came back online serving it.
         */
        SUCCESS,
        /**
         * The files were written but Syncthing is not currently meant to run; applies on next
         * start.
         */
        SUCCESS_PENDING_START,
        /**
         * Writing the files failed; the previous certificate was restored. Carries a detail
         * message.
         */
        FAILED,
        /**
         * Syncthing came online but was not serving the new certificate: it could not load the
         * cert/key pair and generated a replacement self-signed certificate instead of failing.
         * The previous certificate has been restored.
         */
        FAILED_CERT_REJECTED,
        /**
         * Syncthing did not come back online at all; the previous certificate was restored.
         */
        FAILED_NOT_ONLINE
    }

    public interface OnHttpsCertReplaceResultListener {
        void onResult(HttpsCertReplaceResult result, @Nullable String errorDetail);
    }

    public interface OnConfigTransferListener {
        void onResult(boolean success);
    }

    @FunctionalInterface
    private interface MaintenanceTask {
        boolean run();
    }

    /**
     * Indicates the current state of SyncthingService and of Syncthing itself.
     */
    public enum State {
        /**
         * Service is initializing, Syncthing was not started yet.
         */
        INIT,
        /**
         * Syncthing binary is starting.
         */
        STARTING,
        /**
         * Syncthing binary is running,
         * Rest API is available,
         * SyncthingStartupCoordinator finished probing and SyncthingClientHolder is Online.
         */
        ACTIVE,
        /**
         * Syncthing binary is shutting down.
         */
        DISABLED,
        /**
         * There is some problem that prevents Syncthing from running.
         */
        ERROR,
    }

    /**
     * Initialize the service with State.DISABLED as {@link RunConditionMonitor} will
     * send an update if we should run the binary after it got instantiated in
     * {@link #onStartCommand}.
     */
    private State mCurrentState = State.DISABLED;
    private volatile @Nullable GuiConfigDto mStartupGui = null;
    private Thread mSyncthingRunnableThread = null;
    private Handler mHandler;

    private final HashSet<OnServiceStateChangeListener> mOnServiceStateChangeListeners =
        new HashSet<>();
    private final SyncthingServiceBinder mBinder = new SyncthingServiceBinder(this);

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

    private final Runnable mDeferredRestart = this::handleRestartAction;
    private final Runnable mDeferredResetDatabase = this::handleResetDatabaseAction;
    private final Runnable mDeferredResetDeltas = this::handleResetDeltasAction;
    private @Nullable Runnable mDeferredShutdown = null;

    private final ExecutorService mMaintenanceExecutor = Executors.newSingleThreadExecutor();
    private boolean mMaintenanceInProgress = false;
    private volatile boolean mDestroyed = false;
    /**
     * Object that must be locked upon accessing mCurrentState
     */
    private final Object mStateLock = new Object();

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
        mSyncthingClientHolder.setRestartHandler(() -> {
            mHandler.removeCallbacks(mDeferredRestart);
            mHandler.post(mDeferredRestart);
        });
        mSyncSummaryJob = mSyncStatusRepository.observeSyncSummary(summary -> {
            if (mDestroyed || mCurrentState != State.ACTIVE || mNotificationHandler == null) {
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
                 * crashed.
                 * Changing mCurrentState prevents the "defer until syncthing is started" routine
                 * we normally
                 * use for clean shutdown to take place. Instead, we will immediately shutdown
                 * the crashed
                 * instance forcefully.
                 */
                mCurrentState = State.ERROR;
                shutdown(State.DISABLED);
            } else {
                // Graceful shutdown.
                if (mCurrentState == State.STARTING || mCurrentState == State.ACTIVE) {
                    shutdown(State.DISABLED);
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
        } else if (ACTION_OVERRIDE_CHANGES.equals(intent.getAction()) && mCurrentState == State.ACTIVE) {
            mSystemRepository.overrideFolderAsync(intent.getStringExtra(EXTRA_FOLDER_ID));
        } else if (ACTION_REVERT_LOCAL_CHANGES.equals(intent.getAction()) && mCurrentState == State.ACTIVE) {
            mSystemRepository.revertFolderAsync(intent.getStringExtra(EXTRA_FOLDER_ID));
        } else {
            afterFreshServiceInstanceStart();
        }
        return START_STICKY;
    }

    private void handleRestartAction() {
        if (mMaintenanceInProgress) {
            return;
        }
        if (mCurrentState == State.ACTIVE) {
            shutdown(State.INIT);
            launchStartupTask(SyncthingRunnable.Command.main);
        } else if (mCurrentState == State.STARTING) {
            Log.w(TAG, "Deferring ACTION_RESTART until State.STARTING is left");
            mHandler.removeCallbacks(mDeferredRestart);
            mHandler.postDelayed(mDeferredRestart, 1000);
        } else {
            mSyncthingClientHolder.markOffline();
        }
    }

    /**
     * 1. Stop syncthing native if it's running.
     * 2. Reset the database, syncthing native will exit after performing the reset.
     * 3. Relaunch syncthing native if it was previously running.
     */
    private void handleResetDatabaseAction() {
        if (mMaintenanceInProgress) {
            return;
        }
        if (mCurrentState == State.STARTING) {
            Log.w(TAG, "Deferring ACTION_RESET_DATABASE until State.STARTING is left");
            mHandler.removeCallbacks(mDeferredResetDatabase);
            mHandler.postDelayed(mDeferredResetDatabase, 1000);
            return;
        }
        Log.i(TAG, "Invoking reset of database");
        if (mCurrentState != State.DISABLED) {
            // Shutdown synchronously.
            shutdown(mLastDeterminedShouldRun ? State.INIT : State.DISABLED);
        }
        boolean willRestart = false;
        mSyncthingClientHolder.markRestarting();
        try {
            new SyncthingRunnable(this, SyncthingRunnable.Command.resetdatabase).run();
            if (mLastDeterminedShouldRun) {
                willRestart = true;
                launchStartupTask(SyncthingRunnable.Command.main);
            }
        } finally {
            if (!willRestart) {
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
        if (mMaintenanceInProgress) {
            return;
        }
        if (mCurrentState == State.STARTING) {
            Log.w(TAG, "Deferring ACTION_RESET_DELTAS until State.STARTING is left");
            mHandler.removeCallbacks(mDeferredResetDeltas);
            mHandler.postDelayed(mDeferredResetDeltas, 1000);
            return;
        }
        Log.i(TAG, "Invoking reset of delta indexes");
        if (mCurrentState != State.DISABLED) {
            shutdown(State.INIT);
        }
        launchStartupTask(SyncthingRunnable.Command.resetdeltas);
        if (!mLastDeterminedShouldRun) {
            shutdown(State.DISABLED);
        }
    }

    /**
     * Event handler ot catch a fresh service startup right after the run condition evaluation
     * took place
     * and SyncthingNative may be starting in the background meanwhilst or non-present.
     */
    private void afterFreshServiceInstanceStart() {
        LogV("afterFreshServiceInstanceStart: Service started from scratch, SyncthingNative is " + "going to STATE_" + mCurrentState + " meanwhilst ...");
        if (mCurrentState == State.DISABLED) {
            // Read and parse the config from disk.
            try {
                mLocalConfigDataSource.prepareStartupConfigBlocking(null);
            } catch (ConfigXml.OpenConfigException e) {
                mNotificationHandler.showCrashedNotification(R.string.config_read_failed,
                    "afterFreshServiceInstanceStart:OpenConfigException");
                synchronized (mStateLock) {
                    onServiceStateChange(State.ERROR);
                }
                stopSelf();
                return;
            }
        }
    }

    /**
     * After run conditions monitored by {@link RunConditionMonitor} changed and
     * it had an influence on the decision to run/terminate syncthing, this
     * function is called to notify this class to run/terminate the syncthing binary.
     * {@link #onServiceStateChange} is called while applying the decision change.
     */
    private void onShouldRunDecisionChanged(boolean newShouldRunDecision) {
        if (newShouldRunDecision != mLastDeterminedShouldRun) {
            Log.i(TAG,
                "shouldRun decision changed to " + newShouldRunDecision + " according to " +
                    "configured run conditions.");
            mLastDeterminedShouldRun = newShouldRunDecision;
            if (mMaintenanceInProgress) {
                return;
            }

            // React to the shouldRun condition change.
            if (newShouldRunDecision) {
                // Start syncthing.
                switch (mCurrentState) {
                    case DISABLED:
                    case INIT:
                        launchStartupTask(SyncthingRunnable.Command.main);
                        break;
                    case STARTING:
                    case ACTIVE:
                    case ERROR:
                        break;
                    default:
                        break;
                }
            } else {
                // Stop syncthing.
                if (mCurrentState == State.DISABLED) {
                    return;
                }
                shutdown(State.DISABLED);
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
        if (mDestroyed || mMaintenanceInProgress) {
            return;
        }
        State currentState;
        synchronized (mStateLock) {
            currentState = mCurrentState;
        }
        if (currentState == State.ACTIVE || currentState == State.STARTING) {
            mCustomRunConditionsApplier.applyAsync(runConditionMonitor::checkObjectSyncConditions);
            return;
        }
        if (currentState != State.DISABLED && currentState != State.INIT) {
            return;
        }

        Throwable error = mCustomRunConditionsApplier.applyOfflineForStoppedBinaryBlockingOrError(
            runConditionMonitor::checkObjectSyncConditions);
        if (error instanceof ConfigXml.OpenConfigException) {
            mNotificationHandler.showCrashedNotification(R.string.config_read_failed,
                "applyCustomRunConditions:OpenConfigException");
            synchronized (mStateLock) {
                onServiceStateChange(State.ERROR);
            }
            stopSelf();
        } else if (error != null) {
            Log.w(TAG, "applyCustomRunConditions: Failed to apply offline", error);
        }
    }

    /**
     * Prepares to launch the syncthing binary.
     */
    private void launchStartupTask(SyncthingRunnable.Command srCommand) {
        State wrongState = null;
        synchronized (mStateLock) {
            if (mCurrentState != State.DISABLED && mCurrentState != State.INIT) {
                wrongState = mCurrentState;
            }
        }
        if (wrongState != null) {
            Log.e(TAG, "launchStartupTask: Wrong state " + wrongState + " detected. Cancelling.");
            if (wrongState == State.ERROR) {
                mSyncthingClientHolder.markOffline();
            }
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
            synchronized (mStateLock) {
                onServiceStateChange(State.ERROR);
            }
            mSyncthingClientHolder.markOffline();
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
            synchronized (mStateLock) {
                onServiceStateChange(State.ERROR);
            }
            mSyncthingClientHolder.markOffline();
            return;
        }

        // Check mSyncthingRunnable lifecycle and create singleton.
        if (mSyncthingRunnable != null || mSyncthingRunnableThread != null) {
            Log.e(TAG, "onStartupTaskCompleteListener: Syncthing binary lifecycle violated");
            synchronized (mStateLock) {
                onServiceStateChange(State.ERROR);
            }
            mSyncthingClientHolder.markOffline();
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

        synchronized (mStateLock) {
            mStartupGui = startupGui;
            onServiceStateChange(State.STARTING);
        }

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
                mHandler.post(() -> {
                    synchronized (mStateLock) {
                        mCurrentState = State.ERROR;
                    }
                    shutdown(State.DISABLED);
                });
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
        synchronized (mStateLock) {
            if (mCurrentState != State.STARTING || mStartupGui == null) {
                Log.e(TAG,
                    "onApiAvailable: Wrong state " + mCurrentState + " detected. Cancelling " +
                        "callback.");
                return;
            }
            final GuiConfigDto startupGui = mStartupGui;
            configureClientHolder(this, startupGui.buildWebGuiUrl(), startupGui.getApiKey());
            onServiceStateChange(State.ACTIVE);
        }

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
        mMulticastLockController.setSyncthingRunning(false);
        // If maintenance (e.g. importConfig) is still extracting on mMaintenanceExecutor, keep
        // connectionState Transitioning so repositories cannot read/write config.xml underneath
        // it; runWithSyncthingStopped's finally block will call markOffline().
        shutdownInternal(State.DISABLED, true, !mMaintenanceInProgress);
        super.onDestroy();
    }

    /**
     * Stop SyncthingNative and all helpers like event processor and api handler.
     * Sets {@link #mCurrentState} to newState.
     * Performs a synchronous shutdown of the native binary.
     */
    private void shutdown(State newState) {
        shutdownInternal(newState, false, true);
    }

    private void shutdownInternal(State newState, boolean force, boolean markOffline) {
        if (!force && mCurrentState == State.STARTING) {
            Log.w(TAG, "Deferring shutdown until State.STARTING was left");
            if (mDeferredShutdown != null) {
                mHandler.removeCallbacks(mDeferredShutdown);
            }
            mDeferredShutdown = () -> {
                mDeferredShutdown = null;
                shutdownInternal(newState, false, markOffline);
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

        if (newState == State.INIT) {
            mSyncthingClientHolder.markRestarting();
        } else if (mSyncthingRunnable != null || mSyncthingClientHolder.isOnline() || startupInProgress) {
            mSyncthingClientHolder.markStopping();
        }

        synchronized (mStateLock) {
            mStartupGui = null;
            onServiceStateChange(newState);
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

        if (markOffline && (newState == State.DISABLED || newState == State.ERROR)) {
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
     * Register a listener for the syncthing API state changing.
     * The listener is called immediately with the current state, and again whenever the state
     * changes. The call is always from the GUI thread.
     *
     * @see #unregisterOnServiceStateChangeListener
     */
    public void registerOnServiceStateChangeListener(OnServiceStateChangeListener listener) {
        /**
         * Initially send the current state to the new subscriber to make sure it doesn't stay
         * in undefined state forever until the state next change occurs.
         */
        listener.onServiceStateChange(mCurrentState);
        mOnServiceStateChangeListeners.add(listener);
    }

    /**
     * Unregisters a previously registered listener.
     *
     * @see #registerOnServiceStateChangeListener
     */
    public void unregisterOnServiceStateChangeListener(OnServiceStateChangeListener listener) {
        mOnServiceStateChangeListeners.remove(listener);
    }

    /**
     * Called to notify listeners of an API change.
     */
    private void onServiceStateChange(State newState) {
        if (newState == mCurrentState) {
            Log.d(TAG, "onServiceStateChange: Called with unchanged state " + newState);
            return;
        }
        Log.i(TAG, "onServiceStateChange: from " + mCurrentState + " to " + newState);
        mCurrentState = newState;
        if (newState != State.ACTIVE) {
            mLastOnlineDeviceCount = -1;
            mLastTotalSyncCompletion = -2;
        }
        mMulticastLockController.setSyncthingRunning(newState == State.STARTING || newState == State.ACTIVE);
        mHandler.post(() -> {
            mNotificationHandler.updatePersistentNotification(this);
            Iterator<OnServiceStateChangeListener> it = mOnServiceStateChangeListeners.iterator();
            while (it.hasNext()) {
                OnServiceStateChangeListener listener = it.next();
                if (listener != null) {
                    listener.onServiceStateChange(mCurrentState);
                } else {
                    it.remove();
                }
            }
        });
    }

    public State getCurrentState() {
        return mCurrentState;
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

    /**
     * Get backup zip file.
     * Default: /storage/emulated0/backups/syncthing/config.zip
     */
    private final File getBackupZipFile() {
        String defaultPath = "backups/syncthing/config.zip";
        String relPathToZip = mPreferences.getString(Constants.PREF_BACKUP_REL_PATH_TO_ZIP,
            defaultPath);
        // NOTE: somehow we get empty string from the prefs, which crashes the app, use default
        // when that happens
        // TODO: figure out where the empty string is coming from and fix that
        if (relPathToZip.isEmpty()) {
            relPathToZip = defaultPath;
        }
        return new File(Environment.getExternalStorageDirectory(), relPathToZip);
    }

    private void runWithSyncthingStopped(MaintenanceTask ioTask,
                                         boolean reevaluateRunConditions,
                                         OnConfigTransferListener listener) {
        mHandler.post(() -> {
            if (mDestroyed || mMaintenanceInProgress || mCurrentState == State.STARTING) {
                Log.w(TAG, "runWithSyncthingStopped: Busy or starting, aborting");
                listener.onResult(false);
                return;
            }
            mMaintenanceInProgress = true;
            if (mCurrentState != State.DISABLED) {
                shutdownInternal(mLastDeterminedShouldRun ? State.INIT : State.DISABLED, false, false);
            }
            if (mLastDeterminedShouldRun) {
                mSyncthingClientHolder.markRestarting();
            } else {
                mSyncthingClientHolder.markStopping();
            }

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
                            mMaintenanceInProgress = false;
                            if (!mDestroyed) {
                                if (reevaluateRunConditions && mLastDeterminedShouldRun && mRunConditionMonitor != null) {
                                    Throwable error = mCustomRunConditionsApplier
                                        .applyOfflineForStoppedBinaryBlockingOrError(
                                            mRunConditionMonitor::checkObjectSyncConditions);
                                    if (error instanceof ConfigXml.OpenConfigException) {
                                        mNotificationHandler.showCrashedNotification(
                                            R.string.config_read_failed,
                                            "runWithSyncthingStopped:OpenConfigException");
                                        synchronized (mStateLock) {
                                            onServiceStateChange(State.ERROR);
                                        }
                                        mSyncthingClientHolder.markOffline();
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
                                    launchStartupTask(SyncthingRunnable.Command.main);
                                } else {
                                    if (mCurrentState == State.INIT) {
                                        synchronized (mStateLock) {
                                            onServiceStateChange(State.DISABLED);
                                        }
                                    }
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
                mMaintenanceInProgress = false;
                mSyncthingClientHolder.markOffline();
                listener.onResult(false);
            }
        });
    }

    public void exportConfig(OnConfigTransferListener listener) {
        runWithSyncthingStopped(this::exportConfigFiles, false, listener);
    }

    private boolean exportConfigFiles() {
        boolean failSuccess = true;
        Log.d(TAG, "exportConfig BEGIN");

        if (mVersioningCleanupManager != null) {
            Throwable restoreError =
                mVersioningCleanupManager.restorePendingForStoppedBinaryBlocking();
            if (restoreError != null) {
                Log.w(TAG,
                    "exportConfig: Failed to restore pending versioning cleanup intervals",
                    restoreError);
            }
        }

        // Create export dir if non-existant.
        File targetZip = getBackupZipFile();
        targetZip.getParentFile().mkdirs();

        // Export SharedPreferences.
        File sharedPreferencesFile = null;
        FileOutputStream fileOutputStream = null;
        ObjectOutputStream objectOutputStream = null;
        try {
            sharedPreferencesFile = Constants.getSharedPrefsFile(this);
            fileOutputStream = new FileOutputStream(sharedPreferencesFile);
            if (!sharedPreferencesFile.exists()) {
                sharedPreferencesFile.createNewFile();
            }
            objectOutputStream = new ObjectOutputStream(fileOutputStream);
            objectOutputStream.writeObject(mPreferences.getAll());
            objectOutputStream.flush();
            fileOutputStream.flush();
        } catch (IOException e) {
            Log.e(TAG, "exportConfig: Failed to export SharedPreferences #1", e);
            failSuccess = false;
        } finally {
            try {
                if (objectOutputStream != null) {
                    objectOutputStream.close();
                }
                if (fileOutputStream != null) {
                    fileOutputStream.close();
                }
            } catch (IOException e) {
                Log.e(TAG, "exportConfig: Failed to export SharedPreferences #2", e);
            }
        }

        // Make a list of files to backup.
        List<File> includePaths = Arrays.asList(Constants.getConfigFile(this),
            Constants.getPrivateKeyFile(this),
            Constants.getPublicKeyFile(this),
            Constants.getHttpsCertFile(this),
            Constants.getHttpsKeyFile(this),
            Constants.getSharedPrefsFile(this),
            Constants.getIndexDbFolder(this));

        // If user set one, apply a password and encrypt the zip file.
        String zipEncryptionPassword = mPreferences.getString(Constants.PREF_BACKUP_PASSWORD, "");

        // Compress files to zip file.
        try {
            // Delete existing ZIP file to ensure we create a fresh archive instead of appending
            if (targetZip.exists()) {
                targetZip.delete();
            }

            ZipParameters parameters = new ZipParameters();
            parameters.setCompressionMethod(CompressionMethod.DEFLATE);
            parameters.setCompressionLevel(CompressionLevel.NORMAL);

            ZipFile zipFile;
            if (zipEncryptionPassword.isEmpty()) {
                zipFile = new ZipFile(targetZip);
                parameters.setEncryptFiles(false);
            } else {
                zipFile = new ZipFile(targetZip, zipEncryptionPassword.toCharArray());
                parameters.setEncryptFiles(true);
                parameters.setEncryptionMethod(EncryptionMethod.AES);
                parameters.setAesKeyStrength(AesKeyStrength.KEY_STRENGTH_256);
            }

            // Add files.
            for (File includePath : includePaths) {
                if (includePath.exists()) {
                    if (includePath.isFile()) {
                        zipFile.addFile(includePath, parameters);
                    } else if (includePath.isDirectory()) {
                        zipFile.addFolder(includePath, parameters);
                    }
                }
            }

            if (sharedPreferencesFile != null && sharedPreferencesFile.exists()) {
                sharedPreferencesFile.delete();
            }
        } catch (Exception e) {
            Log.w(TAG, "exportConfig: Failed to export config, " + e.getMessage());
            failSuccess = false;
        }
        Log.d(TAG, "exportConfig END");
        return failSuccess;
    }

    @Nullable
    private ZipFile openAndValidateBackupZip() {
        ZipFile zipFile = null;
        Log.d(TAG, "importConfig PRECHECK");

        // Check if ZIP exists.
        File zipFilePath = getBackupZipFile();
        if (!zipFilePath.exists()) {
            Log.e(TAG,
                "importConfig: ZIP file is missing. Please check if it is present at '" + zipFilePath.getAbsolutePath() + "' as specified in the settings screen.");
            return null;
        }

        // Open ZIP file.
        try {
            // If user set one, get password to decrypt the zip file.
            String zipEncryptionPassword = mPreferences.getString(Constants.PREF_BACKUP_PASSWORD,
                "");
            if (zipEncryptionPassword.isEmpty()) {
                zipFile = new ZipFile(zipFilePath);
            } else {
                zipFile = new ZipFile(zipFilePath, zipEncryptionPassword.toCharArray());
                if (!zipFile.isEncrypted()) {
                    Log.e(TAG,
                        "importConfig: ZIP file is not encrypted, but password was specified in " + "settings screen. Try to specify an empty password temporarily.");
                    return null;
                }
            }

            // Check if ZIP archive contains required files.
            List<String> checkFiles = Arrays.asList(Constants.CONFIG_FILE,
                Constants.PRIVATE_KEY_FILE,
                Constants.PUBLIC_KEY_FILE);
            for (final String checkFile : checkFiles) {
                if (zipFile.getFileHeader(checkFile) == null) {
                    Log.e(TAG,
                        "importConfig: Required file not found inside zip [" + checkFile + "]");
                    return null;
                }
            }

            // Test if supplied encryption password is correct.
            String cacheDir = this.getCacheDir().getAbsolutePath();
            zipFile.extractFile(Constants.PUBLIC_KEY_FILE, cacheDir);
            new File(cacheDir, Constants.PUBLIC_KEY_FILE).delete();
        } catch (ZipException e) {
            Log.e(TAG, "importConfig: Failed to open zip, " + e.getMessage());
            return null;
        }
        return zipFile;
    }

    private boolean extractImportedConfig(ZipFile zipFile) {
        boolean failSuccess = true;
        Log.d(TAG, "importConfig BEGIN");

        // Remove database folder if it exists.
        File databasePath = Constants.getIndexDbFolder(this);
        if (databasePath.exists()) {
            Log.d(TAG, "importConfig: Clearing index database");
            try {
                FileUtils.deleteDirectoryRecursively(databasePath);
            } catch (IOException e) {
                Log.e(TAG,
                    "Failed to delete directory '" + databasePath.getAbsolutePath() + "'" + e);
            }
        }

        // Decompress zip file.
        try {
            zipFile.extractAll(this.getFilesDir().getAbsolutePath());
        } catch (ZipException e) {
            Log.e(TAG, "importConfig: Failed to extract zip, " + e.getMessage());
            failSuccess = false;
        }

        // Check if necessary files are present after extraction.
        List<File> checkPaths = Arrays.asList(Constants.getConfigFile(this),
            Constants.getPrivateKeyFile(this),
            Constants.getPublicKeyFile(this),
            Constants.getHttpsCertFile(this),
            Constants.getHttpsKeyFile(this),
            Constants.getSharedPrefsFile(this));
        for (final File checkPath : checkPaths) {
            if (!checkPath.exists()) {
                Log.e(TAG,
                    "importConfig: Missing file after extraction [" + checkPath.getName() + "]");
                failSuccess = false;
            }
        }

        // Import shared preferences.
        File sharedPreferencesFile = Constants.getSharedPrefsFile(this);
        if (sharedPreferencesFile.exists()) {
            Log.d(TAG, "importConfig: Importing shared preferences");
            failSuccess = failSuccess && importConfigSharedPrefs(sharedPreferencesFile);
            sharedPreferencesFile.delete();
        } else {
            mPreferences.edit().remove(Constants.PREF_LOCAL_DEVICE_ID).apply();
        }

        try {
            cleanupImportedFolderDatabases();
        } catch (Exception e) {
            Log.e(TAG, "importConfig: Failed to cleanup invalid folder databases", e);
        }

        if (mVersioningCleanupManager != null) {
            mVersioningCleanupManager.invalidatePendingForReplacedConfig();
        }
        mLocalConfigDataSource.notifyConfigReplaced();
        return failSuccess;
    }

    public void importConfig(OnConfigTransferListener listener) {
        // Precheck zip-файла — это файловый I/O, делаем его в фоне до остановки бинаря.
        try {
            mMaintenanceExecutor.execute(() -> {
                ZipFile zipFile = openAndValidateBackupZip();
                if (zipFile == null) {
                    mHandler.post(() -> listener.onResult(false));
                    return;
                }
                runWithSyncthingStopped(() -> extractImportedConfig(zipFile), true, listener);
            });
        } catch (RejectedExecutionException e) {
            mHandler.post(() -> listener.onResult(false));
        }
    }

    /**
     * Backstop timeout for {@link #verifyRestartAndRollback} in case the state machine never
     * reaches
     * a terminal state (e.g. the binary crashed via a path that doesn't transition to ERROR).
     */
    private static final long HTTPS_CERT_VERIFY_TIMEOUT_MS = 30000;

    /**
     * Replaces the Web GUI HTTPS certificate and key with the supplied PEM bytes, then restarts
     * Syncthing so the new files take effect. If the restart fails to bring the Web GUI back
     * online,
     * the previous certificate and key are restored automatically.
     * <p>
     * The bytes are expected to already be validated (see
     * {@link com.nutomic.syncthingandroid.util.CertificateValidator}).
     * The whole start/stop lifecycle is marshalled onto the main thread because the binary
     * orchestration fields are only safe to touch there.
     */
    public void replaceHttpsCertificate(byte[] certPem,
                                        byte[] keyPem,
                                        OnHttpsCertReplaceResultListener listener) {
        mHandler.post(() -> doReplaceHttpsCertificate(certPem, keyPem, listener));
    }

    /**
     * Deletes the user-supplied HTTPS certificate/key so Syncthing regenerates a fresh self-signed
     * certificate at the next start, then restarts (with rollback on failure).
     */
    public void resetHttpsCertificate(OnHttpsCertReplaceResultListener listener) {
        mHandler.post(() -> doResetHttpsCertificate(listener));
    }

    private void doReplaceHttpsCertificate(byte[] certPem,
                                           byte[] keyPem,
                                           OnHttpsCertReplaceResultListener listener) {
        // shutdown() defers while STARTING; wait it out so our file writes don't race the binary.
        if (mCurrentState == State.STARTING || mMaintenanceInProgress) {
            mHandler.postDelayed(() -> doReplaceHttpsCertificate(certPem, keyPem, listener), 1000);
            return;
        }

        final File certFile = Constants.getHttpsCertFile(this);
        final File keyFile = Constants.getHttpsKeyFile(this);

        // Stop the binary so it releases the cert/key before we overwrite them.
        if (mCurrentState != State.DISABLED) {
            shutdown(mLastDeterminedShouldRun ? State.INIT : State.DISABLED);
        }

        final File certBak = backupFile(certFile);
        final File keyBak = backupFile(keyFile);

        try {
            writeBytesAtomic(certFile, certPem);
            writeBytesAtomic(keyFile, keyPem);
            restrictToOwner(keyFile);
        } catch (IOException e) {
            Log.e(TAG, "doReplaceHttpsCertificate: Failed to write new cert/key", e);
            restoreFile(certBak, certFile);
            restoreFile(keyBak, keyFile);
            if (mLastDeterminedShouldRun) {
                launchStartupTask(SyncthingRunnable.Command.main);
            }
            listener.onResult(HttpsCertReplaceResult.FAILED, e.getMessage());
            return;
        }

        // Captured before the restart so we can tell afterwards whether syncthing is actually
        // serving
        // what we wrote, or replaced it with a self-signed certificate of its own.
        final String expectedFingerprint = CertificateValidator.leafFingerprint(certPem);
        applyCertChangeWithVerify(certFile,
            keyFile,
            certBak,
            keyBak,
            expectedFingerprint,
            listener);
    }

    private void doResetHttpsCertificate(OnHttpsCertReplaceResultListener listener) {
        if (mCurrentState == State.STARTING || mMaintenanceInProgress) {
            mHandler.postDelayed(() -> doResetHttpsCertificate(listener), 1000);
            return;
        }

        final File certFile = Constants.getHttpsCertFile(this);
        final File keyFile = Constants.getHttpsKeyFile(this);

        if (mCurrentState != State.DISABLED) {
            shutdown(mLastDeterminedShouldRun ? State.INIT : State.DISABLED);
        }

        final File certBak = backupFile(certFile);
        final File keyBak = backupFile(keyFile);
        // Removing the files makes syncthing generate a fresh self-signed certificate at startup.
        deleteQuietly(certFile);
        deleteQuietly(keyFile);

        // No expected fingerprint: regenerating is the whole point here, so any certificate
        // syncthing
        // comes up with is the right one.
        applyCertChangeWithVerify(certFile, keyFile, certBak, keyBak, null, listener);
    }

    private void applyCertChangeWithVerify(File certFile,
                                           File keyFile,
                                           @Nullable File certBak,
                                           @Nullable File keyBak,
                                           @Nullable String expectedFingerprint,
                                           OnHttpsCertReplaceResultListener listener) {
        if (mLastDeterminedShouldRun) {
            verifyRestartAndRollback(certFile,
                keyFile,
                certBak,
                keyBak,
                expectedFingerprint,
                listener);
        } else {
            // Not currently meant to run; the new files will take effect on next start.
            deleteQuietly(certBak);
            deleteQuietly(keyBak);
            listener.onResult(HttpsCertReplaceResult.SUCCESS_PENDING_START, null);
        }
    }

    /**
     * Restarts the binary and watches the service state: failure on ERROR / an abnormal
     * STARTING&rarr;DISABLED transition (crashed binary) / a watchdog timeout.
     * <p>
     * Reaching ACTIVE is necessary but <b>not sufficient</b>. When syncthing cannot load the
     * cert/key
     * pair it does not fail — it generates a fresh self-signed certificate, overwrites the
     * files, and
     * starts normally (see {@code lib/api/api.go} {@code getListener}). So success additionally
     * requires the certificate on disk to still be the one we wrote, identified by
     * {@code expectedFingerprint}.
     * <p>
     * On any failure the backed-up cert/key are restored and a known-good instance is brought
     * back up.
     */
    private void verifyRestartAndRollback(File certFile,
                                          File keyFile,
                                          @Nullable File certBak,
                                          @Nullable File keyBak,
                                          @Nullable String expectedFingerprint,
                                          OnHttpsCertReplaceResultListener listener) {
        final boolean[] resolved = {false};
        final boolean[] sawStarting = {false};
        final OnServiceStateChangeListener[] verifyListener = new OnServiceStateChangeListener[1];
        final Runnable[] watchdog = new Runnable[1];
        final HttpsCertReplaceResult[] failureReason = {HttpsCertReplaceResult.FAILED_NOT_ONLINE};

        final Runnable finishFailure = () -> {
            // Stop first, then restore. In the FAILED_CERT_REJECTED case syncthing is running and
            // serving a certificate that differs from the file on disk; restoring the file
            // underneath a live instance would leave SyncthingTrustManager pinning against a
            // certificate that is not the one being served, so any request in that window fails.
            if (mCurrentState != State.DISABLED && mCurrentState != State.INIT) {
                // Force stop even if hung in State.STARTING before restoring cert backups.
                shutdownInternal(State.INIT, true, false);
            }
            restoreFile(certBak, certFile);
            restoreFile(keyBak, keyFile);
            // Bring the previous, known-good certificate back online.
            launchStartupTask(SyncthingRunnable.Command.main);
            listener.onResult(failureReason[0], null);
        };
        final Runnable finishSuccess = () -> {
            if (expectedFingerprint != null && !certFileHasFingerprint(certFile,
                expectedFingerprint)) {
                Log.w(TAG,
                    "verifyRestartAndRollback: Syncthing replaced the supplied certificate " +
                        "with a generated one; rolling back.");
                failureReason[0] = HttpsCertReplaceResult.FAILED_CERT_REJECTED;
                finishFailure.run();
                return;
            }
            deleteQuietly(certBak);
            deleteQuietly(keyBak);
            listener.onResult(HttpsCertReplaceResult.SUCCESS, null);
        };

        watchdog[0] = () -> {
            if (resolved[0]) {
                return;
            }
            resolved[0] = true;
            unregisterOnServiceStateChangeListener(verifyListener[0]);
            if (mCurrentState == State.ACTIVE) {
                finishSuccess.run();
            } else {
                finishFailure.run();
            }
        };

        verifyListener[0] = (state) -> {
            if (resolved[0]) {
                return;
            }
            if (state == State.STARTING) {
                sawStarting[0] = true;
                return;
            }
            final boolean success = (state == State.ACTIVE);
            final boolean failure =
                (state == State.ERROR) || (sawStarting[0] && state == State.DISABLED);
            if (!success && !failure) {
                return;
            }
            resolved[0] = true;
            mHandler.removeCallbacks(watchdog[0]);
            // Defer unregister + lifecycle work out of onServiceStateChange's listener iteration.
            mHandler.post(() -> {
                unregisterOnServiceStateChangeListener(verifyListener[0]);
                if (success) {
                    finishSuccess.run();
                } else {
                    finishFailure.run();
                }
            });
        };

        // registerOnServiceStateChangeListener replays the current state (DISABLED) synchronously;
        // that is ignored because sawStarting is still false.
        registerOnServiceStateChangeListener(verifyListener[0]);
        mHandler.postDelayed(watchdog[0], HTTPS_CERT_VERIFY_TIMEOUT_MS);
        launchStartupTask(SyncthingRunnable.Command.main);
    }

    /**
     * Whether the certificate currently on disk is the one identified by {@code expected}. A
     * missing
     * or unreadable file counts as "not it", which routes to the rollback path.
     */
    private boolean certFileHasFingerprint(File certFile, String expected) {
        try {
            return expected.equals(CertificateValidator.leafFingerprint(Files.toByteArray(certFile)));
        } catch (IOException e) {
            Log.w(TAG, "certFileHasFingerprint: Failed to read " + certFile.getName(), e);
            return false;
        }
    }

    @Nullable
    private File backupFile(File file) {
        if (!file.exists()) {
            return null;
        }
        File bak = new File(file.getParentFile(), file.getName() + ".bak");
        deleteQuietly(bak);
        if (file.renameTo(bak)) {
            return bak;
        }
        Log.w(TAG, "backupFile: Failed to back up " + file.getName());
        return null;
    }

    private void restoreFile(@Nullable File bak, File target) {
        if (bak == null || !bak.exists()) {
            return;
        }
        deleteQuietly(target);
        if (!bak.renameTo(target)) {
            Log.w(TAG, "restoreFile: Failed to restore " + target.getName());
        }
    }

    private void deleteQuietly(@Nullable File file) {
        if (file != null && file.exists() && !file.delete()) {
            Log.w(TAG, "deleteQuietly: Failed to delete " + file.getName());
        }
    }

    private void writeBytesAtomic(File target, byte[] data) throws IOException {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(data);
            fos.flush();
            fos.getFD().sync();
        }
        if (!tmp.renameTo(target)) {
            deleteQuietly(tmp);
            throw new IOException("Failed to rename " + tmp.getName() + " to " + target.getName());
        }
    }

    private void restrictToOwner(File file) {
        // Mirror syncthing core, which writes the HTTPS key with 0600 permissions.
        file.setReadable(false, false);
        file.setReadable(true, true);
        file.setWritable(false, false);
        file.setWritable(true, true);
        file.setExecutable(false, false);
    }

    private void cleanupImportedFolderDatabases() {
        final List<FolderConfigDto> folders;
        try {
            folders = mLocalConfigDataSource.getFoldersBlocking();
        } catch (ConfigXml.OpenConfigException e) {
            Log.w(TAG, "importConfig: Unable to parse imported config for DB cleanup");
            return;
        }

        if (folders == null || folders.isEmpty()) {
            return;
        }

        for (FolderConfigDto folder : folders) {
            if (folder == null || folder.getId().isEmpty()) {
                continue;
            }

            final String folderPathValue = folder.getPath();
            final File folderPath = folderPathValue.isEmpty() ? null : new File(folderPathValue);
            final boolean folderPathMissing = folderPath == null || !folderPath.isDirectory();

            String markerName = folder.getMarkerName();
            if (markerName.isEmpty()) {
                markerName = Constants.FILENAME_STFOLDER;
            }
            final boolean markerMissing = folderPathMissing || !new File(folderPath,
                markerName).exists();

            if (folderPathMissing || markerMissing) {
                Log.i(TAG,
                    "importConfig: Folder path or marker missing for folder id \"" + folder.getId() +
                        "\". Resetting Syncthing database.");
                new SyncthingRunnable(this, SyncthingRunnable.Command.resetdatabase).run();
                break;
            }
        }
    }

    private boolean importConfigSharedPrefs(final File file) {
        Boolean failSuccess = true;
        FileInputStream fileInputStream = null;
        ObjectInputStream objectInputStream = null;
        Map<?, ?> sharedPrefsMap = null;
        try {

            // Read, deserialize shared preferences.
            fileInputStream = new FileInputStream(file);
            objectInputStream = new ObjectInputStream(fileInputStream);
            Object objectFromInputStream = objectInputStream.readObject();
            if (objectFromInputStream instanceof Map) {
                sharedPrefsMap = (Map<?, ?>) objectFromInputStream;

                // Store backup folder to restore it back later in the process.
                String relPathToZip = mPreferences.getString(Constants.PREF_BACKUP_REL_PATH_TO_ZIP,
                    "");
                String backupPassword = mPreferences.getString(Constants.PREF_BACKUP_PASSWORD, "");

                // Prepare a SharedPreferences commit.
                SharedPreferences.Editor editor = mPreferences.edit();
                editor.clear();
                for (Map.Entry<?, ?> e : sharedPrefsMap.entrySet()) {
                    String prefKey = (String) e.getKey();
                    switch (prefKey) {
                        // Preferences that are no longer used and left-overs from previous
                        // versions of the app.
                        case "first_start":
                        case "advanced_folder_picker":
                        case "backup_folder_name":
                        case "bind_network":
                        case "log_to_file":
                        case "notification_type":
                        case "notify_crashes":
                        case "suggest_new_folder_root":
                        case "use_legacy_hashing":
                        case "pref_current_language":
                        case "restartOnWakeup":
                        case "wakelock_while_binary_running":
                        case "use_root":
                        case "important_news_shown_version":
                            LogV("importConfig: Ignoring deprecated pref \"" + prefKey + "\".");
                            break;
                        // Cached information which is not available on SettingsActivity.
                        case Constants.PREF_APP_START_COUNTER:
                        case Constants.PREF_PENDING_VERSIONING_CLEANUP_RESTORE:
                        case Constants.PREF_BTNSTATE_FORCE_START_STOP:
                        case Constants.PREF_DEBUG_FACILITIES_AVAILABLE:
                        case Constants.PREF_EVENT_PROCESSOR_LAST_SYNC_ID:
                        case Constants.PREF_LAST_BINARY_VERSION:
                        case Constants.PREF_LOCAL_DEVICE_ID:
                        case Constants.PREF_LAST_RUN_TIME:
                            LogV("importConfig: Ignoring cache pref \"" + prefKey + "\".");
                            break;
                        default:
                            Log.i(TAG,
                                "importConfig: Adding pref \"" + prefKey + "\" to commit ...");

                            if (e.getValue() == null) {
                                Log.w(TAG,
                                    "importConfig: Ignoring null value for SharedPref \"" + prefKey + "\"");
                                break;
                            }

                            // Legacy backups may store PREF_APP_THEME as Integer; normalize to String.
                            if (Constants.PREF_APP_THEME.equals(prefKey)) {
                                editor.putString(prefKey, String.valueOf(e.getValue()));
                                break;
                            }

                            // The editor only provides typed setters.
                            if (e.getValue() instanceof Boolean) {
                                editor.putBoolean(prefKey, (Boolean) e.getValue());
                            } else if (e.getValue() instanceof String) {
                                editor.putString(prefKey, (String) e.getValue());
                            } else if (e.getValue() instanceof Integer) {
                                editor.putInt(prefKey, (Integer) e.getValue());
                            } else if (e.getValue() instanceof Float) {
                                editor.putFloat(prefKey, (Float) e.getValue());
                            } else if (e.getValue() instanceof Long) {
                                editor.putLong(prefKey, (Long) e.getValue());
                            } else if (e.getValue() instanceof Set) {
                                editor.putStringSet(prefKey,
                                    asSet((Set<?>) e.getValue(), String.class));
                            } else {
                                Log.w(TAG,
                                    "importConfig: SharedPref type " + e.getValue()
                                        .getClass()
                                        .getName() + " is unknown");
                            }
                            break;
                    }
                }
                editor.putString(Constants.PREF_BACKUP_REL_PATH_TO_ZIP, relPathToZip);
                editor.putString(Constants.PREF_BACKUP_PASSWORD, backupPassword);

                /**
                 * If all shared preferences have been added to the commit successfully,
                 * apply the commit.
                 */
                failSuccess = failSuccess && editor.commit();
            } else {
                Log.e(TAG, "importConfig: Invalid object stream");
            }
        } catch (IOException | ClassNotFoundException e) {
            Log.e(TAG, "importConfig: Failed to import SharedPreferences #1", e);
            failSuccess = false;
        } finally {
            try {
                if (objectInputStream != null) {
                    objectInputStream.close();
                }
                if (fileInputStream != null) {
                    fileInputStream.close();
                }
            } catch (IOException e) {
                Log.e(TAG, "importConfig: Failed to import SharedPreferences #2", e);
            }
        }
        return failSuccess;
    }

    public static <T> Set<T> asSet(Set<?> c, Class<? extends T> type) {
        if (c == null) {
            return null;
        }
        Set<T> set = new HashSet<T>();
        for (Object o : c) {
            set.add(type.cast(o));
        }
        return set;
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
        writer.println("st.state=" + mCurrentState);
        writer.println("st.shouldRun=" + mLastDeterminedShouldRun);
        writer.println("st.apiOnline=" + mSyncthingClientHolder.isOnline());
        writer.println("st.reason=" + getRunDecisionExplanation().replace("\n", " | "));
    }
}
