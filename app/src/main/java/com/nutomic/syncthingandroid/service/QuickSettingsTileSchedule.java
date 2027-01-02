package com.nutomic.syncthingandroid.service;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.os.Build;
import android.content.Intent;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.util.Log;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;
import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.SyncthingApp;
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder;
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState;
import javax.inject.Inject;
import kotlinx.coroutines.Job;

import static com.nutomic.syncthingandroid.service.RunConditionMonitor.ACTION_SYNC_TRIGGER_FIRED;
import static com.nutomic.syncthingandroid.service.RunConditionMonitor.EXTRA_BEGIN_ACTIVE_TIME_WINDOW;

@RequiresApi(api = Build.VERSION_CODES.N)
public class QuickSettingsTileSchedule extends TileService {

    private static final String TAG = "QuickSettingsTileSchedule";
    private static final boolean ENABLE_VERBOSE_LOG = false;

    private int mTilesAvailableState = Tile.STATE_INACTIVE;

    public QuickSettingsTileSchedule() {
    }

    private Context mContext;
    private boolean mInjected = false;
    private @Nullable Job mStateObserverJob = null;

    @Inject SharedPreferences mPreferences;
    @Inject SyncthingClientHolder mClientHolder;

    private final SharedPreferences.OnSharedPreferenceChangeListener mPrefListener = new SharedPreferences.OnSharedPreferenceChangeListener() {
        @Override
        public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String pref) {
            if (pref == null || !pref.equals(Constants.PREF_BTNSTATE_FORCE_START_STOP)) return;
            refreshTile();
        }
    };

    private void ensureInjected() {
        if (mInjected) {
            return;
        }
        ((SyncthingApp) getApplication()).component().inject(this);
        mContext = getApplication().getApplicationContext();
        mInjected = true;
    }

    private void stopObserving() {
        if (mStateObserverJob != null) {
            mStateObserverJob.cancel(null);
            mStateObserverJob = null;
        }
        if (mPreferences != null) {
            mPreferences.unregisterOnSharedPreferenceChangeListener(mPrefListener);
        }
    }

    @Override
    public void onStopListening() {
        LogV("onStopListening()");
        stopObserving();
        super.onStopListening();
    }

    @Override
    public void onDestroy() {
        LogV("onDestroy()");
        stopObserving();
        super.onDestroy();
    }

    @Override
    public void onStartListening() {
        LogV("onStartListening()");
        if (getQsTile() != null) {
            ensureInjected();
            mPreferences.registerOnSharedPreferenceChangeListener(mPrefListener);
            if (mStateObserverJob != null) {
                mStateObserverJob.cancel(null);
            }
            mStateObserverJob = mClientHolder.observeConnectionState(this::onConnectionStateChanged);
            refreshTile();
        }
        super.onStartListening();
    }

    @Override
    public void onClick() {
        if (getQsTile().getState() == Tile.STATE_UNAVAILABLE) {
            return;
        }
        ensureInjected();
        LocalBroadcastManager localBroadcastManager = LocalBroadcastManager.getInstance(mContext);
        Intent intent = new Intent(ACTION_SYNC_TRIGGER_FIRED);
        intent.putExtra(EXTRA_BEGIN_ACTIVE_TIME_WINDOW, true);
        localBroadcastManager.sendBroadcast(intent);
    }

    private void refreshTile() {
        if (setTileUnavailable()) {
            return;
        }
        updateTile(mTilesAvailableState);
    }

    private boolean setTileUnavailable() {
        Tile tile = getQsTile();
        if (tile == null) return false;

        // look through running services to see whether the app is currently running
        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        boolean syncthingRunning = false;
        for (ActivityManager.RunningServiceInfo service : am.getRunningServices(Integer.MAX_VALUE)) {
            if (SyncthingService.class.getName().equals(service.service.getClassName())) {
                syncthingRunning = true;
                break;
            }
        }

        // disable tile if app is not running, schedule is off, or syncthing is force-started/stopped
        if (syncthingRunning && mPreferences.getBoolean(Constants.PREF_RUN_ON_TIME_SCHEDULE, false) && mPreferences.getInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, Constants.BTNSTATE_NO_FORCE_START_STOP) == Constants.BTNSTATE_NO_FORCE_START_STOP) {
            return false;
        }

        updateTile(Tile.STATE_UNAVAILABLE);
        return true;
    }

    private void updateTile(int newState) {
        Tile tile = getQsTile();
        if (tile == null) return;
        if (newState == tile.getState()) return;

        tile.setState(newState);

        String label;
        Resources res = mContext.getResources();
        if (newState == Tile.STATE_INACTIVE || newState == Tile.STATE_ACTIVE) {
            label = res.getString(R.string.qs_schedule_label_minutes, Integer.parseInt(mPreferences.getString(Constants.PREF_SYNC_DURATION_MINUTES, "5")));
        } else {
            label = res.getString(R.string.qs_schedule_disabled);
        }
        tile.setLabel(label);

        tile.updateTile();
    }

    private void onConnectionStateChanged(SyncthingConnectionState state) {
        LogV(String.format("onConnectionStateChanged: %s", state.toString()));

        mTilesAvailableState = (state instanceof SyncthingConnectionState.Online
                || state == SyncthingConnectionState.Transitioning.Starting.INSTANCE)
                ? Tile.STATE_ACTIVE
                : Tile.STATE_INACTIVE;
        refreshTile();
    }

    private void LogV(String logMessage) {
        if (!ENABLE_VERBOSE_LOG) return;
        Log.v(TAG, logMessage);
    }
}
