package com.nutomic.syncthingandroid.activities;

import android.annotation.SuppressLint;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.text.TextUtils;
import android.util.Log;
import android.util.SparseArray;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.ActionBarDrawerToggle;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.core.view.GravityCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.fragment.app.FragmentStatePagerAdapter;
import androidx.lifecycle.ViewModelProvider;
import androidx.viewpager.widget.ViewPager;

import com.google.android.material.floatingactionbutton.FloatingActionButton;
import com.google.android.material.tabs.TabLayout;
import com.nutomic.syncthingandroid.R;
import com.nutomic.syncthingandroid.SyncthingApp;
import com.nutomic.syncthingandroid.fragments.DeviceIdDialogFragment;
import com.nutomic.syncthingandroid.fragments.DeviceListFragment;
import com.nutomic.syncthingandroid.fragments.DrawerFragment;
import com.nutomic.syncthingandroid.fragments.FolderListFragment;
import com.nutomic.syncthingandroid.fragments.StatusFragment;
import com.nutomic.syncthingandroid.http.retrofit.DeviceRepository;
import com.nutomic.syncthingandroid.http.retrofit.OptionsRepository;
import com.nutomic.syncthingandroid.http.retrofit.SyncStatusRepository;
import com.nutomic.syncthingandroid.http.retrofit.SyncthingClientHolder;
import com.nutomic.syncthingandroid.http.retrofit.data.dto.DeviceConfigDto;
import com.nutomic.syncthingandroid.main.MainUiEffect;
import com.nutomic.syncthingandroid.main.MainUiState;
import com.nutomic.syncthingandroid.main.MainViewModel;
import com.nutomic.syncthingandroid.onboarding.OnboardingActivity;
import com.nutomic.syncthingandroid.service.AppPrefs;
import com.nutomic.syncthingandroid.service.Constants;
import com.nutomic.syncthingandroid.service.SyncthingService;
import com.nutomic.syncthingandroid.service.SyncthingServiceBinder;
import com.nutomic.syncthingandroid.util.PermissionUtil;
import com.nutomic.syncthingandroid.util.Util;

import java.util.List;
import java.util.Objects;

import javax.inject.Inject;

/**
 * Shows {@link FolderListFragment} and
 * {@link DeviceListFragment} in different tabs, and
 * {@link DrawerFragment} in the navigation drawer.
 */
public class MainActivity extends SyncthingActivity
    implements SyncthingService.OnServiceStateChangeListener {

    private static final String TAG = "MainActivity";

    private Boolean ENABLE_VERBOSE_LOG = false;

    private static final int FOLDER_FRAGMENT_ID = 0;
    private static final int DEVICE_FRAGMENT_ID = 1;
    private static final int STATUS_FRAGMENT_ID = 2;

    /**
     * Intent action to exit app.
     */
    public static final String ACTION_EXIT =
        ".MainActivity.EXIT";

    private AlertDialog mUsageReportingDialog;
    private String mRenderedUsageReportingReport;
    private Dialog mRestartDialog;
    private boolean mLoadingQrDevice = false;

    private SyncthingService.State mSyncthingServiceState = SyncthingService.State.INIT;

    private ViewPager mViewPager;

    private final SparseArray<Fragment> mPagerFragments = new SparseArray<>();
    private DrawerFragment mDrawerFragment;

    private ActionBarDrawerToggle mDrawerToggle;
    private DrawerLayout mDrawerLayout;
    private FloatingActionButton mExitFab;

    private Intent mLastIntent;

    @Inject
    public SharedPreferences mPreferences;
    @Inject
    OptionsRepository mOptionsRepository;
    @Inject
    DeviceRepository mDeviceRepository;
    @Inject
    SyncthingClientHolder mClientHolder;
    @Inject
    SyncStatusRepository mSyncStatusRepository;
    private MainViewModel mViewModel;
    private final Handler mUIRefreshHandler = new Handler();

    private OnBackPressedCallback mBackPressedCallback = new OnBackPressedCallback(true) {
        @Override
        public void handleOnBackPressed() {
            if (mDrawerLayout.isDrawerOpen(GravityCompat.START)) {
                // Close drawer on back button press.
                closeDrawer();
            } else {
                /**
                 * Leave MainActivity in its state as the home button was pressed.
                 * This will avoid waiting for the loading spinner when getting back
                 * and give changes to do UI updates based on EventProcessor in the future.
                 */
                moveTaskToBack(true);
            }
        }
    };

    private Runnable mUIRefreshRunnable = new Runnable() {
        @Override
        public void run() {
            onTimerEvent();
            mUIRefreshHandler.postDelayed(this, Constants.GUI_UPDATE_INTERVAL);
        }
    };

    /**
     * Handles various dialogs based on current state.
     */
    @Override
    public void onServiceStateChange(SyncthingService.State currentState) {
        mSyncthingServiceState = currentState;
        for (int i = 0; i < mPagerFragments.size(); i++) {
            Fragment fragment = mPagerFragments.valueAt(i);
            if (fragment instanceof SyncthingService.OnServiceStateChangeListener) {
                ((SyncthingService.OnServiceStateChangeListener) fragment)
                    .onServiceStateChange(currentState);
            }
        }
        // Update status light indicating if syncthing is running.
        Button btnDisabled = (Button) findViewById(R.id.btnDisabled);
        Button btnStarting = (Button) findViewById(R.id.btnStarting);
        Button btnActive = (Button) findViewById(R.id.btnActive);
        if (btnDisabled != null && btnStarting != null && btnActive != null) {
            btnActive.setVisibility(currentState == SyncthingService.State.ACTIVE ? View.VISIBLE
                : View.GONE);
            btnStarting.setVisibility(currentState == SyncthingService.State.STARTING ?
                View.VISIBLE : View.GONE);
            btnDisabled.setVisibility(currentState != SyncthingService.State.ACTIVE && currentState != SyncthingService.State.STARTING ? View.VISIBLE : View.GONE);
        }

        switch (currentState) {
            case ERROR:
                finish();
                break;
        }
        updateTotalSyncProgressBar();
    }

    /**
     * Returns the unix timestamp at which the app was first installed.
     */
    private long getFirstStartTime() {
        PackageManager pm = getPackageManager();
        long firstInstallTime = 0;
        try {
            firstInstallTime = pm.getPackageInfo(getPackageName(), 0).firstInstallTime;
        } catch (PackageManager.NameNotFoundException e) {
            Log.w(TAG, "This should never happen", e);
        }
        return firstInstallTime;
    }

    /**
     * Initializes tab navigation.
     */
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ((SyncthingApp) getApplication()).component().inject(this);
        mViewModel = new ViewModelProvider(
            this,
            MainViewModel.factory(mOptionsRepository, mClientHolder, getFirstStartTime())
        ).get(MainViewModel.class);
        mViewModel.observeUiState(this, this::renderUsageReportingDialog);
        mViewModel.observeEffects(this, this::handleViewModelEffect);
        ENABLE_VERBOSE_LOG = AppPrefs.getPrefVerboseLog(mPreferences);
        if (ENABLE_VERBOSE_LOG) {
            Util.testPathEllipsis();
        }

        setContentView(R.layout.activity_main);
        mDrawerLayout = findViewById(R.id.drawer_layout);
        mViewPager = findViewById(R.id.pager);

        // Initialize the exit FloatingActionButton
        mExitFab = findViewById(R.id.fabExit);
        mExitFab.setOnClickListener(v -> doExit());

        // Update FAB visibility based on service configuration
        updateExitFabVisibility();

        FragmentManager fm = getSupportFragmentManager();
        mDrawerFragment = (DrawerFragment) fm.findFragmentById(R.id.drawer);
        if (mDrawerFragment == null) {
            mDrawerFragment = new DrawerFragment();
            fm.beginTransaction().replace(R.id.drawer, mDrawerFragment).commitAllowingStateLoss();
        }
        setupViewPager();

        mDrawerToggle = new Toggle(this, mDrawerLayout, mDrawerFragment);
        mDrawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED);
        mDrawerLayout.addDrawerListener(mDrawerToggle);

        /**
         * SyncthingService needs to be started from this activity as the user
         * can directly launch this activity from the recent activity switcher.
         */
        Intent serviceIntent = new Intent(this, SyncthingService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent);
        } else {
            startService(serviceIntent);
        }

        onNewIntent(getIntent());

        // Register OnBackPressedCallback
        getOnBackPressedDispatcher().addCallback(this, mBackPressedCallback);
    }


    @Override
    protected void onNewIntent(Intent intent) {
        mLastIntent = intent;
        super.onNewIntent(intent);
    }

    private void setupViewPager() {
        final int numPages = 3;
        FragmentStatePagerAdapter sectionsPagerAdapter =
            new FragmentStatePagerAdapter(
                getSupportFragmentManager(),
                FragmentStatePagerAdapter.BEHAVIOR_SET_USER_VISIBLE_HINT
            ) {
                @NonNull
                @Override
                public Fragment getItem(int position) {
                    return switch (position) {
                        case FOLDER_FRAGMENT_ID -> new FolderListFragment();
                        case DEVICE_FRAGMENT_ID -> new DeviceListFragment();
                        case STATUS_FRAGMENT_ID -> new StatusFragment();
                        default ->
                            throw new IllegalArgumentException("Invalid tab position: " + position);
                    };
                }

                @NonNull
                @Override
                public Object instantiateItem(@NonNull ViewGroup container, int position) {
                    Fragment fragment = (Fragment) super.instantiateItem(container, position);
                    mPagerFragments.put(position, fragment);
                    if (fragment instanceof SyncthingService.OnServiceStateChangeListener) {
                        ((SyncthingService.OnServiceStateChangeListener) fragment)
                            .onServiceStateChange(mSyncthingServiceState);
                    }
                    return fragment;
                }

                @Override
                public void destroyItem(@NonNull ViewGroup container,
                                        int position,
                                        @NonNull Object object) {
                    mPagerFragments.remove(position);
                    super.destroyItem(container, position, object);
                }

                @Override
                public int getCount() {
                    return numPages;
                }

                @Override
                public CharSequence getPageTitle(int position) {
                    return switch (position) {
                        case FOLDER_FRAGMENT_ID ->
                            getResources().getString(R.string.folders_fragment_title);
                        case DEVICE_FRAGMENT_ID ->
                            getResources().getString(R.string.devices_fragment_title);
                        case STATUS_FRAGMENT_ID ->
                            getResources().getString(R.string.status_fragment_title);
                        default -> String.valueOf(position);
                    };
                }
            };
        mViewPager.setAdapter(sectionsPagerAdapter);
        TabLayout tabLayout = findViewById(R.id.tabContainer);
        tabLayout.setupWithViewPager(mViewPager);
    }

    @Override
    public void onPause() {
        stopUIRefreshHandler();
        super.onPause();
    }

    @Override
    public void onResume() {
        // Check if storage permission has been revoked at runtime.
        if (!PermissionUtil.haveStoragePermission(this)) {
            startActivity(new Intent(this, OnboardingActivity.class));
            this.finish();
            super.onResume();
            return;
        }
        if (!PermissionUtil.haveLocalNetworkPermission(this)) {
            startActivity(new Intent(this, OnboardingActivity.class));
            this.finish();
            super.onResume();
            return;
        }

        // Evaluate run conditions to detect changes made to the metered wifi flags.
        SyncthingService mSyncthingService = getService();
        if (mSyncthingService != null) {
            mSyncthingService.evaluateRunConditions();
        }

        startUIRefreshHandler();

        // Update FAB visibility in case settings changed
        updateExitFabVisibility();

        String action = mLastIntent.getAction();
        if (action != null) {
            if (ACTION_EXIT.equals(action)) {
                Log.i(TAG, "Exit app requested by notification action");
                stopService(new Intent(this, SyncthingService.class));
                finishAndRemoveTask();
            }
        }

        super.onResume();
    }

    @Override
    public void onStop() {
        dismissUsageReportingDialog();
        super.onStop();
    }

    @Override
    public void onDestroy() {
        dismissUsageReportingDialog();
        super.onDestroy();
        SyncthingService mSyncthingService = getService();
        if (mSyncthingService != null) {
            mSyncthingService.unregisterOnServiceStateChangeListener(this);
            mSyncthingService.unregisterOnServiceStateChangeListener(mDrawerFragment);
        }
    }

    @Override
    public void onServiceConnected(ComponentName componentName, IBinder iBinder) {
        super.onServiceConnected(componentName, iBinder);
        SyncthingServiceBinder syncthingServiceBinder = (SyncthingServiceBinder) iBinder;
        SyncthingService syncthingService = syncthingServiceBinder.getService();
        syncthingService.registerOnServiceStateChangeListener(this);
        syncthingService.registerOnServiceStateChangeListener(mDrawerFragment);
    }

    /**
     * Saves current tab index and fragment states.
     */
    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        Util.dismissDialogSafe(mRestartDialog, this);
    }

    @Override
    protected void onPostCreate(Bundle savedInstanceState) {
        super.onPostCreate(savedInstanceState);

        Toolbar toolbar = (Toolbar) findViewById(R.id.toolbar);
        if (toolbar != null) {
            toolbar.setNavigationIcon(R.drawable.btn_menu);
            toolbar.setNavigationOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View view) {
                    mDrawerLayout.openDrawer(GravityCompat.START);
                }
            });
        }

        mDrawerToggle.syncState();

        ActionBar actionBar = getSupportActionBar();
        if (actionBar != null) {
            actionBar.setHomeButtonEnabled(true);
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        mDrawerToggle.onConfigurationChanged(newConfig);
    }

    private void startUIRefreshHandler() {
        LogV("startUIRefreshHandler");
        mUIRefreshHandler.removeCallbacks(mUIRefreshRunnable);
        mUIRefreshHandler.post(mUIRefreshRunnable);
    }

    private void stopUIRefreshHandler() {
        LogV("stopUIRefreshHandler");
        mUIRefreshHandler.removeCallbacks(mUIRefreshRunnable);
    }

    public void showRestartDialog() {
        mRestartDialog = new AlertDialog.Builder(this)
            .setMessage(R.string.dialog_confirm_restart)
            .setPositiveButton(android.R.string.yes,
                (dialogInterface, i1) -> this.startService(new Intent(this, SyncthingService.class)
                    .setAction(SyncthingService.ACTION_RESTART)))
            .setNegativeButton(android.R.string.no, null)
            .create();
        mRestartDialog.show();
    }

    public void showQrCodeDialog() {
        String deviceId = mPreferences.getString(Constants.PREF_LOCAL_DEVICE_ID, "");
        if (TextUtils.isEmpty(deviceId)) {
            Toast.makeText(this, R.string.could_not_access_deviceid, Toast.LENGTH_SHORT).show();
            return;
        }
        DeviceConfigDto cachedLocal = mDeviceRepository.getCachedLocalDevice();
        if (cachedLocal != null) {
            showDeviceIdDialog(cachedLocal.getDisplayName(), deviceId);
            return;
        }
        if (mLoadingQrDevice) {
            return;
        }
        mLoadingQrDevice = true;
        mDeviceRepository.loadLocalDevice(this, loaded -> {
            mLoadingQrDevice = false;
            if (isFinishing() || isDestroyed() || getSupportFragmentManager().isStateSaved()) {
                return;
            }
            String deviceName = loaded != null ? loaded.getDisplayName() : "";
            showDeviceIdDialog(deviceName, deviceId);
        });
    }

    private void showDeviceIdDialog(String deviceName, String deviceId) {
        DeviceIdDialogFragment.Companion.show(
            getSupportFragmentManager(),
            deviceName.trim(),
            deviceId,
            true
        );
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        return mDrawerToggle.onOptionsItemSelected(item) || super.onOptionsItemSelected(item);
    }

    /**
     * Handles drawer opened and closed events, toggling option menu state.
     */
    private static class Toggle extends ActionBarDrawerToggle {

        private final DrawerFragment drawerFragment;

        public Toggle(AppCompatActivity activity,
                      DrawerLayout drawerLayout,
                      DrawerFragment drawerFragment) {
            super(activity, drawerLayout, R.string.open_main_menu, R.string.close_main_menu);
            setDrawerIndicatorEnabled(false);
            this.drawerFragment = drawerFragment;
        }

        @Override
        public void onDrawerOpened(View drawerView) {
            super.onDrawerOpened(drawerView);
            drawerFragment.drawerOpened();
        }

        @Override
        public void onDrawerSlide(View drawerView, float slideOffset) {
            super.onDrawerSlide(drawerView, 0);
        }
    }

    /**
     * Closes the drawer. Use when navigating away from activity.
     */
    public void closeDrawer() {
        mDrawerLayout.closeDrawer(GravityCompat.START);
    }

    /**
     * Toggles the drawer on menu button press.
     */
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent e) {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            if (!mDrawerLayout.isDrawerOpen(GravityCompat.START)) {
                mDrawerLayout.openDrawer(GravityCompat.START);
            } else {
                closeDrawer();
            }
            return true;
        } else if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && mDrawerLayout.isDrawerOpen(
            GravityCompat.START)) {
            closeDrawer();
            return true;
        }
        return super.onKeyDown(keyCode, e);
    }

    private void handleViewModelEffect(MainUiEffect effect) {
        if (effect instanceof MainUiEffect.ShowToast toast) {
            Toast.makeText(this, toast.getResId(), toast.getLength()).show();
        }
    }

    private void renderUsageReportingDialog(MainUiState state) {
        String report = state.getUsageReportingDialogReport();
        if (report == null) {
            dismissUsageReportingDialog();
            return;
        }
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (
            Objects.equals(report, mRenderedUsageReportingReport) &&
                mUsageReportingDialog != null &&
                mUsageReportingDialog.isShowing()
        ) {
            return;
        }

        dismissUsageReportingDialog();
        final DialogInterface.OnClickListener listener = (dialog, which) -> {
            switch (which) {
                case DialogInterface.BUTTON_POSITIVE:
                    mViewModel.onUsageReportingDecision(true);
                    break;
                case DialogInterface.BUTTON_NEGATIVE:
                    mViewModel.onUsageReportingDecision(false);
                    break;
                case DialogInterface.BUTTON_NEUTRAL:
                    final Intent intent = new Intent(MainActivity.this, WebViewActivity.class);
                    intent.putExtra(WebViewActivity.EXTRA_WEB_URL,
                        getString(R.string.syncthing_usage_stats_url));
                    startActivity(intent);
                    // Clear only local dialog refs so returning from WebViewActivity re-shows it.
                    if (mUsageReportingDialog != null) {
                        mUsageReportingDialog.setOnCancelListener(null);
                        mUsageReportingDialog = null;
                    }
                    mRenderedUsageReportingReport = null;
                    break;
            }
        };

        @SuppressLint("InflateParams")
        View v = LayoutInflater.from(MainActivity.this)
            .inflate(R.layout.dialog_usage_reporting, null);
        TextView tv = v.findViewById(R.id.example);
        tv.setText(report);
        mRenderedUsageReportingReport = report;
        mUsageReportingDialog = new AlertDialog.Builder(MainActivity.this)
            .setTitle(R.string.usage_reporting_dialog_title)
            .setView(v)
            .setPositiveButton(R.string.yes, listener)
            .setNegativeButton(R.string.no, listener)
            .setNeutralButton(R.string.open_website, listener)
            .setOnCancelListener(dialog -> mViewModel.onUsageReportingDialogDismissed())
            .show();
    }

    private void dismissUsageReportingDialog() {
        if (mUsageReportingDialog != null) {
            mUsageReportingDialog.setOnCancelListener(null);
            if (mUsageReportingDialog.isShowing() && !isDestroyed()) {
                try {
                    mUsageReportingDialog.dismiss();
                } catch (IllegalArgumentException ignored) {
                    // Window already detached.
                }
            }
            mUsageReportingDialog = null;
        }
        mRenderedUsageReportingReport = null;
    }

    // The timer is periodically triggering while the user is looking at the UI.
    private void onTimerEvent() {
        updateTotalSyncProgressBar();
    }

    @SuppressLint("SetTextI18n")
    private void updateTotalSyncProgressBar() {
        View topRelTotalSyncProgress = (View) findViewById(R.id.topRelTotalSyncProgress);
        ProgressBar pbTotalSyncComplete = (ProgressBar) findViewById(R.id.pbTotalSyncComplete);
        TextView tvTotalSyncComplete = (TextView) findViewById(R.id.tvTotalSyncComplete);
        if (topRelTotalSyncProgress == null ||
            pbTotalSyncComplete == null ||
            tvTotalSyncComplete == null) {
            return;
        }

        if (!mClientHolder.isOnline()) {
            topRelTotalSyncProgress.setVisibility(View.GONE);
            return;
        }

        int totalSyncCompletePercent = mSyncStatusRepository.getTotalSyncCompletion();
        Boolean showTotalSyncProgress = (
            (mSyncthingServiceState == SyncthingService.State.ACTIVE) &&
                (totalSyncCompletePercent != -1)
        );
        if (!showTotalSyncProgress) {
            topRelTotalSyncProgress.setVisibility(View.GONE);
            return;
        }
        topRelTotalSyncProgress.setVisibility(View.VISIBLE);
        pbTotalSyncComplete.setProgress(totalSyncCompletePercent);
        tvTotalSyncComplete.setText(Integer.toString(totalSyncCompletePercent));
    }

    /**
     * Updates the visibility of the exit FAB based on service configuration.
     * FAB is hidden when app is configured to run as a service to avoid confirmation dialogs.
     */
    private void updateExitFabVisibility() {
        if (mExitFab != null && mPreferences != null) {
            boolean runAsService = mPreferences.getBoolean(Constants.PREF_START_SERVICE_ON_BOOT,
                false);
            boolean showQuickExitButton =
                mPreferences.getBoolean(Constants.PREF_SHOW_QUICK_EXIT_BUTTON,
                true);
            mExitFab.setVisibility(runAsService || !showQuickExitButton ? View.GONE : View.VISIBLE);
        }
    }

    /**
     * Exits the application by stopping the service and finishing the activity.
     * This method is called directly from the FAB since it's only visible when safe to exit.
     * Also called from drawer's exit button
     */
    public void doExit() {
        if (isFinishing()) {
            return;
        }
        Log.i(TAG, "Exiting app on user request");
        stopService(new Intent(this, SyncthingService.class));
        finishAndRemoveTask();
    }

    private void LogV(String logMessage) {
        if (ENABLE_VERBOSE_LOG) {
            Log.v(TAG, logMessage);
        }
    }

}
