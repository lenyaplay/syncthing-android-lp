package com.nutomic.syncthingandroid.fragments;

import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import androidx.annotation.Nullable;
import androidx.fragment.app.ListFragment;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;
import android.text.TextUtils;
import android.util.Log;
import android.view.Menu;
import android.view.MenuInflater;
import android.view.MenuItem;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;

import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.SyncthingApp;
import com.nutomic.syncthingandroid.activities.MainActivity;
import com.nutomic.syncthingandroid.activities.SyncthingActivity;
import com.nutomic.syncthingandroid.http.retrofit.SyncStatusRepository;
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder;
import com.nutomic.syncthingandroid.http.retrofit.SyncthingConnectionState;
import com.nutomic.syncthingandroid.http.retrofit.SystemRepository;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.SystemStatusDto;
import com.nutomic.syncthingandroid.model.Connection;
import com.nutomic.syncthingandroid.service.AppPrefs;
import com.nutomic.syncthingandroid.service.Constants;
import com.nutomic.syncthingandroid.service.SyncthingService;
import com.nutomic.syncthingandroid.settings.SettingsActivity;
import com.nutomic.syncthingandroid.util.Util;
import com.nutomic.syncthingandroid.views.SegmentedButton;
import com.nutomic.syncthingandroid.views.SegmentedButton.OnClickListenerSegmentedButton;

import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;
import java.text.NumberFormat;

import javax.inject.Inject;

import static com.nutomic.syncthingandroid.service.RunConditionMonitor.ACTION_UPDATE_SHOULDRUN_DECISION;

/**
 * Displays why syncthing is running or disabled.
 */
public class StatusFragment extends ListFragment {

    private static final String TAG = "StatusFragment";

    private Boolean ENABLE_VERBOSE_LOG = false;

    @Inject SharedPreferences mPreferences;
    @Inject SyncthingClientHolder mClientHolder;
    @Inject SyncStatusRepository mSyncStatusRepository;
    @Inject SystemRepository mSystemRepository;

    private Runnable mRestApiQueryRunnable = new Runnable() {
        @Override
        public void run() {
            onTimerEvent();
            mRestApiQueryHandler.postDelayed(this, Constants.REST_UPDATE_INTERVAL);
        }
    };

    private MainActivity mActivity;
    private ArrayAdapter mAdapter;
    private final Handler mRestApiQueryHandler = new Handler();
    private Boolean mLastVisibleToUser = false;
    private SegmentedButton btnForceStartStop;
    /**
     * Object that must be locked upon accessing the status holders.
     */
    private final Object mStatusHolderLock = new Object();

    /**
     * Status holders, filled on callbacks.
     */
    private String mRamUsage = "";
    private String mDownload = "";
    private String mUpload = "";
    private String mAnnounceServer = "";
    private String mUptime = "";

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ((SyncthingApp) getActivity().getApplication()).component().inject(this);
        ENABLE_VERBOSE_LOG = AppPrefs.getPrefVerboseLog(mPreferences);
    }

    @Override
    public void setUserVisibleHint(boolean isVisibleToUser)
    {
        super.setUserVisibleHint(isVisibleToUser);
        if (isVisibleToUser) {
            // User switched to the current tab, start handler.
            startRestApiQueryHandler();
        } else {
            // User switched away to another tab, stop handler.
            stopRestApiQueryHandler();
        }
        mLastVisibleToUser = isVisibleToUser;
    }

    @Override
    public void onPause() {
        stopRestApiQueryHandler();
        super.onPause();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (mLastVisibleToUser) {
            startRestApiQueryHandler();
        }
    }

    private void startRestApiQueryHandler() {
        LogV("startUpdateListHandler");
        mRestApiQueryHandler.removeCallbacks(mRestApiQueryRunnable);
        mRestApiQueryHandler.post(mRestApiQueryRunnable);
    }

    private void stopRestApiQueryHandler() {
        LogV("stopUpdateListHandler");
        mRestApiQueryHandler.removeCallbacks(mRestApiQueryRunnable);
    }

    @Override
    public View onCreateView(LayoutInflater inflater, ViewGroup container,
            Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_status, container, false);
    }

    @Override
    public void onViewCreated(View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        mAdapter = new ArrayAdapter(getActivity(), android.R.layout.simple_list_item_1);
        setListAdapter(mAdapter);
        setHasOptionsMenu(true);
        mClientHolder.observeConnectionState(getViewLifecycleOwner(), state -> updateStatus());
        updateStatus();
    }

    @Override
    public void onActivityCreated(Bundle savedInstanceState) {
        super.onActivityCreated(savedInstanceState);
        mActivity = (MainActivity) getActivity();

        // Create button group.
        btnForceStartStop = (SegmentedButton) mActivity.findViewById(R.id.forceStartStop);
        btnForceStartStop.clearButtons();
        btnForceStartStop.addButtons(
                getString(R.string.button_follow_run_conditions),
                getString(R.string.button_force_start),
                getString(R.string.button_force_stop)
        );
        btnForceStartStop.setOnClickListener(new OnClickListenerSegmentedButton() {
                @Override
                public void onClick(int index) {
                    onBtnForceStartStopClick(index);
                }
        });

        // Restore last state of button group.
        int prefBtnStateForceStartStop = mPreferences.getInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, Constants.BTNSTATE_NO_FORCE_START_STOP);
        btnForceStartStop.setPushedButtonIndex(prefBtnStateForceStartStop);
        mPreferences.registerOnSharedPreferenceChangeListener(mPrefListener);
    }

    @Override
    public void onCreateOptionsMenu(Menu menu, MenuInflater inflater) {
        inflater.inflate(R.menu.status_list, menu);
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == R.id.open_preferences) {
            startActivity(new Intent(getContext(), SettingsActivity.class));
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private final SharedPreferences.OnSharedPreferenceChangeListener mPrefListener = new SharedPreferences.OnSharedPreferenceChangeListener() {
        @Override
        public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String pref) {
            if (pref != null && pref.equals(Constants.PREF_BTNSTATE_FORCE_START_STOP))
                btnForceStartStop.setPushedButtonIndex(mPreferences.getInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, Constants.BTNSTATE_NO_FORCE_START_STOP));
        }
    };

    private void updateStatus() {
        SyncthingActivity syncthingActivity = (SyncthingActivity) getActivity();
        if (syncthingActivity == null || getView() == null || syncthingActivity.isFinishing()) {
            return;
        }
        SyncthingService syncthingService = syncthingActivity.getService();
        if (syncthingService == null) {
            return;
        }

        // Add status line showing the syncthing service state.
        SyncthingConnectionState state = mClientHolder.getConnectionState().getValue();
        ArrayList<String> statusItems = new ArrayList<String>();
        if (state instanceof SyncthingConnectionState.Transitioning.Starting
                || state instanceof SyncthingConnectionState.Transitioning.Restarting
                || state instanceof SyncthingConnectionState.Transitioning.Maintenance) {
            statusItems.add(getString(R.string.syncthing_starting));
        } else if (state instanceof SyncthingConnectionState.Online) {
            statusItems.add(getString(R.string.syncthing_running));
        } else if (state instanceof SyncthingConnectionState.Offline.Error) {
            statusItems.add(getString(R.string.syncthing_has_crashed));
        } else {
            statusItems.add(getString(R.string.syncthing_not_running));
        }

        // Add explanation why syncthing is (not) running.
        if (state instanceof SyncthingConnectionState.Online
                || state instanceof SyncthingConnectionState.Offline.Disabled
                || state instanceof SyncthingConnectionState.Transitioning.Stopping) {
            statusItems.add(getString(R.string.reason) + "\n" +
                "- " + syncthingService.getRunDecisionExplanation().trim().replace("\n", "\n- "));
        }

        // Add status holders refreshed by callbacks to the list.
        if (state instanceof SyncthingConnectionState.Online) {
            synchronized (mStatusHolderLock) {
                if (!TextUtils.isEmpty(mUptime)) {
                    statusItems.add(getString(R.string.uptime) + ": " + mUptime);
                }
                if (!TextUtils.isEmpty(mRamUsage)) {
                    statusItems.add(getString(R.string.ram_usage) + ": " + mRamUsage);
                }
                if (!TextUtils.isEmpty(mDownload)) {
                    statusItems.add(getString(R.string.download_title) + ": " + mDownload);
                }
                if (!TextUtils.isEmpty(mUpload)) {
                    statusItems.add(getString(R.string.upload_title) + ": " + mUpload);
                }
                if (!TextUtils.isEmpty(mAnnounceServer)) {
                    statusItems.add(getString(R.string.announce_server) + ": " + mAnnounceServer);
                }
            }
        }

        // Update list contents.
        mAdapter.setNotifyOnChange(false);
        mAdapter.clear();
        mAdapter.addAll(statusItems);
        mAdapter.notifyDataSetChanged();
    }

    /**
     * Invokes status callbacks via syncthing's REST API
     * while the user is looking at the current tab.
     */
    private void onTimerEvent() {
        MainActivity mainActivity = (MainActivity) getActivity();
        if (mainActivity == null) {
            return;
        }
        if (mainActivity.isFinishing()) {
            return;
        }
        if (!mClientHolder.isOnline()) {
            updateStatus();
            return;
        }

        // Trigger a deduplicated refresh of device connections and stats.
        mSyncStatusRepository.refreshRemoteDeviceStatusAsync();

        // onReceiveSystemStatus will call {@link #updateStatus}.
        mSystemRepository.getSystemStatusAsync(this::onReceiveSystemStatus);
    }

    /**
     * Populates status holders with status received via {@link SystemRepository#getSystemStatusAsync}.
     */
    private void onReceiveSystemStatus(SystemStatusDto systemStatus) {
        if (getActivity() == null) {
            return;
        }
        NumberFormat percentFormat = NumberFormat.getPercentInstance();
        percentFormat.setMaximumFractionDigits(2);
        int announceTotal = systemStatus.getDiscoveryMethods();
        int announceConnected = announceTotal - systemStatus.getDiscoveryErrors().size();
        synchronized (mStatusHolderLock) {
            mRamUsage = Util.readableFileSize(mActivity, systemStatus.getSys());
            mAnnounceServer = (announceTotal == 0) ?
                    "" :
                    String.format(Locale.getDefault(), "%1$d/%2$d", announceConnected, announceTotal);

            /**
             * Calculate readable uptime.
             */
            long uptimeDays = TimeUnit.SECONDS.toDays(systemStatus.getUptime());
            long uptimeHours = TimeUnit.SECONDS.toHours(systemStatus.getUptime()) - TimeUnit.DAYS.toHours(uptimeDays);
            long uptimeMinutes = TimeUnit.SECONDS.toMinutes(systemStatus.getUptime()) - TimeUnit.HOURS.toMinutes(uptimeHours) - TimeUnit.DAYS.toMinutes(uptimeDays);
            if (uptimeDays > 0) {
                mUptime = String.format(Locale.getDefault(), "%dd %02dh %02dm", uptimeDays, uptimeHours, uptimeMinutes);
            } else if (uptimeHours > 0) {
                mUptime = String.format(Locale.getDefault(), "%dh %02dm", uptimeHours, uptimeMinutes);
            } else {
                mUptime = String.format(Locale.getDefault(), "%dm", uptimeMinutes);
            }

            Connection total = mClientHolder.isOnline()
                    ? mSyncStatusRepository.getTotalConnectionStatistic()
                    : new Connection();

            /**
             * "Hide" rates on the UI if they are lower than 1 KByte/sec. We don't like to
             * bother the user looking at discovery or index exchange traffic.
             */
            mDownload = (total.inBits / 8 < 1024) ? "0 B/s" : Util.readableTransferRate(mActivity, total.inBits);
            mDownload += " (" + Util.readableFileSize(mActivity, total.inBytesTotal) + ")";
            mUpload = (total.outBits / 8 < 1024) ? "0 B/s" : Util.readableTransferRate(mActivity, total.outBits);
            mUpload += " (" + Util.readableFileSize(mActivity, total.outBytesTotal) + ")";
        }
        updateStatus();
    }

    private void onBtnForceStartStopClick(int index) {
        LogV("onBtnForceStartStopClick");

        // Note: "index" is equivalent to the defined integer "Constants.PREF_BTNSTATE_*" values.
        SharedPreferences.Editor editor = mPreferences.edit();
        editor.putInt(Constants.PREF_BTNSTATE_FORCE_START_STOP, index);
        editor.apply();

        // Notify {@link RunConditionMonitor} that the button's state changed.
        LocalBroadcastManager localBroadcastManager = LocalBroadcastManager.getInstance(mActivity);
        Intent intent = new Intent(ACTION_UPDATE_SHOULDRUN_DECISION);
        localBroadcastManager.sendBroadcast(intent);
    }

    private void LogV(String logMessage) {
        if (ENABLE_VERBOSE_LOG) {
            Log.v(TAG, logMessage);
        }
    }
}
