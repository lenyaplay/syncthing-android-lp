package com.nutomic.syncthingandroid;

import android.app.Application;
import android.os.StrictMode;

import androidx.preference.PreferenceManager;

import com.nutomic.syncthingandroid.events.PendingOffersNotificationSyncer;
import com.nutomic.syncthingandroid.events.SyncthingEventProcessor;
import com.nutomic.syncthingandroid.service.ConfigBackupManager;
import com.nutomic.syncthingandroid.util.RecentTasksController;

import javax.inject.Inject;

public class SyncthingApp extends Application {

    @Inject
    DaggerComponent mComponent;

    @Inject
    ConfigBackupManager mConfigBackupManager;

    @Inject
    SyncthingEventProcessor mEventProcessor;

    @Inject
    PendingOffersNotificationSyncer mPendingOffersNotificationSyncer;

    // SharedPreferences keeps weak listener references, so retain the controller for this process.
    private RecentTasksController mRecentTasksController;

    @Override
    public void onCreate() {
        super.onCreate();

        DaggerDaggerComponent.factory().create(this, new SyncthingModule(this)).inject(this);

        // Fast-path synchronous crash recovery before any Activity or repository reads config.xml.
        mConfigBackupManager.recoverInterruptedImportSyncIfNeeded();

        mEventProcessor.start();
        mPendingOffersNotificationSyncer.start();

        mRecentTasksController = new RecentTasksController(this,
                PreferenceManager.getDefaultSharedPreferences(this));
        mRecentTasksController.start();

        // Set VM policy to avoid crash when sending folder URI to file manager.
        StrictMode.VmPolicy vmPolicy = new StrictMode.VmPolicy.Builder()
                .detectAll()
                .penaltyLog()
                .build();
        StrictMode.setVmPolicy(vmPolicy);

        /*
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P)
        {
            StrictMode.ThreadPolicy threadPolicy = new StrictMode.ThreadPolicy.Builder()
                .permitAll()
                .build();
            StrictMode.setThreadPolicy(threadPolicy);
        }
        */
    }

    public DaggerComponent component() {
        return mComponent;
    }
}
