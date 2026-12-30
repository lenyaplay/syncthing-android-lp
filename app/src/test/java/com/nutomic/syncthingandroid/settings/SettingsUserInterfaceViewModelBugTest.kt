package com.nutomic.syncthingandroid.settings

import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.ViewModelStore
import com.google.common.truth.Truth.assertThat
import com.nutomic.syncthingandroid.http.retrofit.GuiRepository
import com.nutomic.syncthingandroid.service.Constants
import io.mockk.every
import io.mockk.mockk
import org.junit.Test

class SettingsUserInterfaceViewModelBugTest {

    /**
     * Verifies S2-Bug6: factory reads legacy Integer PREF_APP_THEME values imported from old
     * backups without throwing ClassCastException.
     */
    @Test
    fun factory_handlesLegacyIntAppThemePrefWithoutClassCastException() {
        val prefs = mockk<SharedPreferences>()
        every { prefs.all } returns mapOf(Constants.PREF_APP_THEME to AppCompatDelegate.MODE_NIGHT_YES)
        every { prefs.getString(Constants.PREF_APP_THEME, any()) } throws
            ClassCastException("java.lang.Integer cannot be cast to java.lang.String")
        val guiRepository = mockk<GuiRepository>(relaxed = true)

        val vm =
            SettingsUserInterfaceViewModel.factory(prefs, guiRepository)
                .create(
                    SettingsUserInterfaceViewModel::class.java,
                    androidx.lifecycle.viewmodel.CreationExtras.Empty,
                )

        assertThat(vm.appTheme.value).isEqualTo(AppTheme.DARK)
    }
}
