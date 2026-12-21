package com.nutomic.syncthingandroid.settings

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.EntryProviderScope
import com.nutomic.syncthingandroid.R
import me.zhanghai.compose.preference.Preference
import java.util.Locale

fun EntryProviderScope<SettingsRoute>.settingsAboutEntry(
    aboutViewModel: () -> SettingsAboutViewModel,
) {
    entry<SettingsRoute.About> {
        val vm = remember { aboutViewModel() }
        val uiState by vm.uiState.collectAsStateWithLifecycle()
        SettingsAboutScreen(uiState)
    }
}

fun Long.formatBytes(si: Boolean = false): String {
    val bytes = coerceAtLeast(0L)
    val unit = if (si) 1000.0 else 1024.0
    if (bytes < unit) return "$bytes\u00A0B"
    val prefixes = if (si) "kMGTPE" else "KMGTPE"
    var value = bytes.toDouble()
    var exp = -1
    while (value >= unit && exp < prefixes.lastIndex) {
        value /= unit
        exp++
    }
    val suffix = if (si) "${prefixes[exp]}B" else "${prefixes[exp]}iB"
    return String.format(Locale.getDefault(), "%.1f\u00A0%s", value, suffix)
}

@Composable
fun SettingsAboutScreen(uiState: AboutUiState) {
    val navigator = LocalSettingsNavigator.current
    val uriHandler = LocalUriHandler.current

    val loading = stringResource(R.string.state_loading)
    val unknown = stringResource(R.string.state_unknown)

    val state = when (uiState) {
        AboutUiState.Loading -> AboutState(
            appVersion = loading,
            coreVersion = loading,
            dbSize = loading,
            fileLimit = loading,
        )

        is AboutUiState.Content -> AboutState(
            appVersion = uiState.appVersion ?: unknown,
            coreVersion = uiState.syncthingVersion ?: unknown,
            dbSize = uiState.dbSizeBytes?.formatBytes(si = true) ?: unknown,
            fileLimit = uiState.fileLimit ?: unknown,
        )
    }
    SettingsScaffold(
        title = stringResource(R.string.category_about),
    ) {
        item {
            Preference(
                title = { Text(stringResource(R.string.app_version_title)) },
                summary = { Text(state.appVersion) },
            )
        }
        item {
            Preference(
                title = { Text(stringResource(R.string.syncthing_version_title)) },
                summary = { Text(state.coreVersion) },
            )
        }
        item {
            Preference(
                title = { Text(stringResource(R.string.syncthing_database_size)) },
                summary = { Text(state.dbSize) },
            )
        }
        item {
            Preference(
                title = { Text(stringResource(R.string.os_open_file_limit)) },
                summary = { Text(state.fileLimit) },
            )
        }
        item {
            val stForumUri = stringResource(R.string.syncthing_forum_url)
            Preference(
                title = { Text(stringResource(R.string.syncthing_forum_title)) },
                summary = { Text(stringResource(R.string.syncthing_forum_summary)) },
                onClick = { uriHandler.openUri(stForumUri) },
            )
        }
        item {
            val pizzaUri = stringResource(R.string.pizza_url)
            Preference(
                title = { Text(stringResource(R.string.pizza_url_title)) },
                summary = { Text(stringResource(R.string.pizza_url_summary)) },
                onClick = { uriHandler.openUri(pizzaUri) },
            )
        }
        item {
            val stPrivacyPolicyUri = stringResource(R.string.privacy_policy_url)
            Preference(
                title = { Text(stringResource(R.string.privacy_title)) },
                summary = { Text(stringResource(R.string.privacy_summary)) },
                onClick = { uriHandler.openUri(stPrivacyPolicyUri) },
            )
        }
        item {
            Preference(
                title = { Text(stringResource(R.string.open_source_licenses_title)) },
                summary = { Text(stringResource(R.string.open_source_licenses_summary)) },
                onClick = { navigator.navigateTo(SettingsRoute.Licenses) },
            )
        }
    }
}

data class AboutState(
    val appVersion: String = "",
    val coreVersion: String = "",
    val dbSize: String = "",
    val fileLimit: String = ""
)
