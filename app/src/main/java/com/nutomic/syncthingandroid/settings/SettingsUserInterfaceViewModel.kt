package com.nutomic.syncthingandroid.settings

import android.content.SharedPreferences
import android.util.Log
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.http.retrofit.GuiRepository
import com.nutomic.syncthingandroid.http.retrofit.data.dto.PatchGuiConfigDto
import com.nutomic.syncthingandroid.service.Constants
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

private const val TAG = "SettingsUserInterfaceVM"
private const val DEFAULT_APP_THEME = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM.toString()

sealed interface SettingsUserInterfaceEffect {
    data class ApplyNightMode(val nightMode: Int) : SettingsUserInterfaceEffect
}

enum class AppTheme(
    val prefValue: String,
    val nightMode: Int,
    val webGuiTheme: String,
    @param:StringRes val labelRes: Int,
) {
    FOLLOW_SYSTEM(
        prefValue = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM.toString(),
        nightMode = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
        webGuiTheme = "default",
        labelRes = R.string.preference_app_theme_follow_system,
    ),
    LIGHT(
        prefValue = AppCompatDelegate.MODE_NIGHT_NO.toString(),
        nightMode = AppCompatDelegate.MODE_NIGHT_NO,
        webGuiTheme = "light",
        labelRes = R.string.preference_app_theme_follow_light,
    ),
    DARK(
        prefValue = AppCompatDelegate.MODE_NIGHT_YES.toString(),
        nightMode = AppCompatDelegate.MODE_NIGHT_YES,
        webGuiTheme = "dark",
        labelRes = R.string.preference_app_theme_follow_dark,
    );

    companion object {
        fun fromPrefValue(value: String?): AppTheme =
            entries.firstOrNull { it.prefValue == value } ?: FOLLOW_SYSTEM
    }
}

class SettingsUserInterfaceViewModel(
    private val readAppTheme: () -> String,
    private val writeAppTheme: (String) -> Unit,
    private val guiRepository: GuiRepository,
) : ViewModel() {
    private val _appTheme = MutableStateFlow(AppTheme.fromPrefValue(readAppTheme()))
    val appTheme: StateFlow<AppTheme> = _appTheme.asStateFlow()

    private val _effects = Channel<SettingsUserInterfaceEffect>(Channel.BUFFERED)
    val effects: Flow<SettingsUserInterfaceEffect> = _effects.receiveAsFlow()

    /**
     * Updates the app theme in strict order:
     * 1. Writes [newTheme] to `SharedPreferences` synchronously (before Activity recreation) and
     *    updates [appTheme].
     * 2. Patches `gui.theme` in Syncthing via [GuiRepository.patchGui] (runs in `appScope`,
     *    survives recreation).
     * 3. Emits [SettingsUserInterfaceEffect.ApplyNightMode] to apply night mode in the UI.
     */
    fun onAppThemeChanged(newTheme: AppTheme) {
        if (newTheme == _appTheme.value) return

        writeAppTheme(newTheme.prefValue)
        _appTheme.value = newTheme

        viewModelScope.launch {
            guiRepository.patchGui(PatchGuiConfigDto(theme = newTheme.webGuiTheme)).onFailure {
                error ->
                Log.w(TAG, "Failed to update Web GUI theme", error)
            }
        }

        _effects.trySend(SettingsUserInterfaceEffect.ApplyNightMode(newTheme.nightMode))
    }

    companion object {
        fun factory(
            sharedPreferences: SharedPreferences,
            guiRepository: GuiRepository,
        ): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SettingsUserInterfaceViewModel(
                    readAppTheme = {
                        sharedPreferences.getString(Constants.PREF_APP_THEME, DEFAULT_APP_THEME)
                            ?: DEFAULT_APP_THEME
                    },
                    writeAppTheme = { theme ->
                        sharedPreferences.edit {
                            putString(Constants.PREF_APP_THEME, theme)
                        }
                    },
                    guiRepository = guiRepository,
                )
            }
        }
    }
}
