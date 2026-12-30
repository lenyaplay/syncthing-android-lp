package com.nutomic.syncthingandroid.settings

import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.EntryProviderScope
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.service.Constants
import me.zhanghai.compose.preference.ListPreference
import me.zhanghai.compose.preference.SwitchPreference
import me.zhanghai.compose.preference.rememberPreferenceState

fun EntryProviderScope<SettingsRoute>.settingsUserInterfaceEntry(
    userInterfaceViewModel: () -> SettingsUserInterfaceViewModel,
) {
    entry<SettingsRoute.UserInterface> {
        val vm = remember { userInterfaceViewModel() }
        SettingsUserInterfaceScreen(vm = vm)
    }
}

@Composable
fun SettingsUserInterfaceScreen(
    vm: SettingsUserInterfaceViewModel,
) {
    val resources = LocalResources.current
    val theme by vm.appTheme.collectAsStateWithLifecycle()
    val expertMode = rememberPreferenceState(Constants.PREF_EXPERT_MODE, false)
    val startInWebGui = rememberPreferenceState(Constants.PREF_START_INTO_WEB_GUI, false)
    val hideFromRecents = rememberPreferenceState(Constants.PREF_HIDE_FROM_RECENTS, false)
    val showQuickExitButton = rememberPreferenceState(Constants.PREF_SHOW_QUICK_EXIT_BUTTON, true)

    LaunchedEffect(vm) {
        vm.effects.collect { effect ->
            when (effect) {
                is SettingsUserInterfaceEffect.ApplyNightMode -> {
                    AppCompatDelegate.setDefaultNightMode(effect.nightMode)
                }
            }
        }
    }

    SettingsScaffold(
        title = stringResource(R.string.category_user_interface),
    ) {
        item {
            ListPreference(
                title = { Text(stringResource(R.string.preference_app_theme_title)) },
                summary = { Text(stringResource(theme.labelRes)) },
                value = theme,
                onValueChange = vm::onAppThemeChanged,
                values = AppTheme.entries,
                valueToText = { AnnotatedString(resources.getString(it.labelRes)) },
            )
        }
        item {
            SwitchPreference(
                title = { Text(stringResource(R.string.expert_mode_title)) },
                summary = { Text(stringResource(R.string.expert_mode_summary)) },
                state = expertMode,
            )
        }
        item {
            SwitchPreference(
                title = { Text(stringResource(R.string.start_into_web_gui_title)) },
                summary = { Text(stringResource(R.string.start_into_web_gui_summary)) },
                state = startInWebGui,
            )
        }
        item {
            SwitchPreference(
                title = { Text(stringResource(R.string.hide_from_recents_title)) },
                summary = { Text(stringResource(R.string.hide_from_recents_summary)) },
                state = hideFromRecents,
            )
        }
        item {
            SwitchPreference(
                title = { Text(stringResource(R.string.show_quick_exit_button_title)) },
                state = showQuickExitButton,
            )
        }
    }
}
