package com.nutomic.syncthingandroid;

import android.content.Context;

import com.nutomic.syncthingandroid.device.DeviceActivity;
import com.nutomic.syncthingandroid.events.EventModule;
import com.nutomic.syncthingandroid.folder.FolderActivity;
import com.nutomic.syncthingandroid.activities.MainActivity;
import com.nutomic.syncthingandroid.activities.PhotoShootActivity;
import com.nutomic.syncthingandroid.activities.ShareActivity;
import com.nutomic.syncthingandroid.activities.SyncConditionsActivity;
import com.nutomic.syncthingandroid.fragments.DeviceListFragment;
import com.nutomic.syncthingandroid.fragments.DrawerFragment;
import com.nutomic.syncthingandroid.fragments.FolderListFragment;
import com.nutomic.syncthingandroid.fragments.StatusFragment;
import com.nutomic.syncthingandroid.http.retrofit.NetworkModule;
import com.nutomic.syncthingandroid.onboarding.OnboardingActivity;
import com.nutomic.syncthingandroid.recentchanges.RecentChangesActivity;
import com.nutomic.syncthingandroid.receiver.AppConfigReceiver;
import com.nutomic.syncthingandroid.service.QuickSettingsTileSchedule;
import com.nutomic.syncthingandroid.service.RunConditionMonitor;
import com.nutomic.syncthingandroid.service.SyncthingRunnable;
import com.nutomic.syncthingandroid.service.SyncthingService;
import com.nutomic.syncthingandroid.settings.SettingsActivity;
import com.nutomic.syncthingandroid.webgui.WebGuiActivity;

import javax.inject.Singleton;

import dagger.BindsInstance;
import dagger.Component;

@Singleton
@Component(modules = {
        SyncthingModule.class,
        NetworkModule.class,
        CoroutineScopesModule.class,
        EventModule.class
})
public interface DaggerComponent {
    void inject(AppConfigReceiver appConfigReceiver);

    void inject(DeviceActivity activity);

    void inject(DeviceListFragment fragment);

    void inject(DrawerFragment fragment);

    void inject(FolderActivity activity);

    void inject(FolderListFragment fragment);

    void inject(MainActivity activity);

    void inject(OnboardingActivity onboardingActivity);

    void inject(PhotoShootActivity photoShootActivity);

    void inject(QuickSettingsTileSchedule tileService);

    void inject(RecentChangesActivity recentChangesActivity);

    void inject(RunConditionMonitor runConditionMonitor);

    void inject(SettingsActivity settingsActivity);

    void inject(ShareActivity activity);

    void inject(StatusFragment fragment);

    void inject(SyncConditionsActivity activity);

    void inject(SyncthingApp app);

    void inject(SyncthingRunnable syncthingRunnable);

    void inject(SyncthingService service);

    void inject(WebGuiActivity webGuiActivity);

    @Component.Factory
    interface Factory {
        DaggerComponent create(
                @BindsInstance Context context,
                SyncthingModule module
        );
    }
}
