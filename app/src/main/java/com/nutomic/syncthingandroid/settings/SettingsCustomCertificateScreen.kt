package com.nutomic.syncthingandroid.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Warning
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.EntryProviderScope
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.service.HttpsCertReplaceResult
import com.nutomic.syncthingandroid.util.CertificateValidator
import me.zhanghai.compose.preference.Preference
import me.zhanghai.compose.preference.PreferenceCategory

/**
 * Upper bound on a picked certificate or key file. Generous for PEM — a full chain is a few KiB — while
 * keeping both files small enough to sit in the saved-instance-state Bundle, which travels over a
 * Binder transaction with a hard size limit shared process-wide.
 */
private const val MAX_PEM_BYTES = 64 * 1024

/** Relative to [R.string.wiki_url], matching how the onboarding pages link into the wiki. */
private const val CUSTOM_CERT_WIKI_PATH =
    "/tips-and-tricks/Use-a-custom-HTTPS-certificate-for-the-Web-GUI.md"

fun EntryProviderScope<SettingsRoute>.settingsCustomCertificateEntry(
    customCertificateViewModel: () -> SettingsCustomCertificateViewModel,
) {
    entry<SettingsRoute.CustomCertificate> {
        val vm = remember { customCertificateViewModel() }
        SettingsCustomCertificateScreen(vm = vm)
    }
}

@Composable
fun SettingsCustomCertificateScreen(
    vm: SettingsCustomCertificateViewModel,
) {
    val context = LocalContext.current
    val uiState by vm.uiState.collectAsStateWithLifecycle()

    var showResetDialog by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(vm) {
        vm.refreshCurrentCertificateInfo()
    }

    val certPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        readPicked(context, uri)?.let { (name, bytes) ->
            vm.onCertSelected(name, bytes)
        }
    }
    val keyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        readPicked(context, uri)?.let { (name, bytes) ->
            vm.onKeySelected(name, bytes)
        }
    }

    val validation = uiState.validation
    val applyFailure = uiState.applyFailure
    val applying = uiState.applying

    SettingsScaffold(title = stringResource(R.string.webui_custom_cert_title)) {
        item {
            PreferenceCategory(
                title = { Text(stringResource(R.string.preference_category_explanation)) }
            )
        }
        item {
            Preference(
                title = { Text(stringResource(R.string.custom_cert_explanation)) }
            )
        }

        item { CurrentCertificateCard(uiState.currentInfo) }

        item {
            Preference(
                title = { Text(stringResource(R.string.custom_cert_select_cert)) },
                summary = { Text(uiState.certName ?: stringResource(R.string.custom_cert_not_selected)) },
                enabled = !applying,
                onClick = { certPicker.launch(arrayOf("*/*")) },
            )
        }
        item {
            Preference(
                title = { Text(stringResource(R.string.custom_cert_select_key)) },
                summary = { Text(uiState.keyName ?: stringResource(R.string.custom_cert_not_selected)) },
                enabled = !applying,
                onClick = { keyPicker.launch(arrayOf("*/*")) },
            )
        }

        validation?.let { result ->
            val parseError = result.parseError
            if (parseError != null) {
                item { CheckRow(CertificateValidator.Status.FAIL, parseError, null) }
            } else {
                result.checks.forEach { check ->
                    item {
                        CheckRow(check.status, stringResource(checkTitle(check.check)), check.detail)
                    }
                }
            }
        }

        applyFailure?.let { failure ->
            item { ApplyFailureCard(applyFailureMessage(failure)) }
        }

        // Offered whenever the user is stuck — a rejected file or a failed apply. Both are cases where
        // the wiki page (root CA installation, full chain, matching key) is the actual answer.
        val blockedByChecks = validation?.let { result ->
            result.parseError != null ||
                    result.checks.any { it.status == CertificateValidator.Status.FAIL }
        } == true
        if (blockedByChecks || applyFailure != null) {
            item { HelpRow() }
        }

        item {
            Preference(
                title = {
                    Button(
                        onClick = vm::onApplyClicked,
                        enabled = uiState.canApply,
                        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                    ) {
                        Text(stringResource(R.string.custom_cert_apply))
                    }
                },
                summary = {
                    Box(
                        modifier = Modifier.height(24.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        AnimatedVisibility(
                            visible = applying,
                            enter = fadeIn(animationSpec = tween(durationMillis = 120)),
                            exit = fadeOut(animationSpec = tween(durationMillis = 120)),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(12.dp))
                                Text(
                                    text = stringResource(R.string.custom_cert_applying),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            )
        }
        item {
            Preference(
                title = { Text(stringResource(R.string.custom_cert_reset_title)) },
                summary = { Text(stringResource(R.string.custom_cert_reset_summary)) },
                enabled = uiState.canReset,
                onClick = { showResetDialog = true },
            )
        }
    }

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text(stringResource(R.string.custom_cert_reset_title)) },
            text = { Text(stringResource(R.string.custom_cert_reset_question)) },
            confirmButton = {
                TextButton(onClick = {
                    showResetDialog = false
                    vm.onResetConfirmed()
                }) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun CurrentCertificateCard(info: CertificateValidator.CertInfo?) {
    PreferenceCategory(
        title = { Text(stringResource(R.string.custom_cert_current_title)) },
    )
    Preference(
        title = {
            if (info == null) {
                Text(stringResource(R.string.custom_cert_current_none))
            } else {
                Text(stringResource(R.string.custom_cert_subject, info.subject))
                Text(stringResource(R.string.custom_cert_issuer, info.issuer))
                Text(stringResource(R.string.custom_cert_expires, info.notAfter))
                Text(stringResource(if (info.selfSigned) R.string.custom_cert_self_signed else R.string.custom_cert_ca_signed))
            }
        },
    )
}

@Composable
private fun CheckRow(status: CertificateValidator.Status, title: String, detail: String?) {
    val (icon, tint) = when (status) {
        CertificateValidator.Status.PASS -> Icons.Filled.CheckCircle to Color(0xFF2E7D32)
        CertificateValidator.Status.WARN -> Icons.Filled.Warning to Color(0xFFF9A825)
        CertificateValidator.Status.FAIL -> Icons.Filled.Error to MaterialTheme.colorScheme.error
    }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(16.dp))
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (!detail.isNullOrBlank()) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun checkTitle(check: CertificateValidator.Check): Int = when (check) {
    CertificateValidator.Check.CHAIN -> R.string.cert_check_chain
    CertificateValidator.Check.TRUST -> R.string.cert_check_trust
    CertificateValidator.Check.VALIDITY -> R.string.cert_check_validity
    CertificateValidator.Check.KEY -> R.string.cert_check_key
}

@Composable
private fun applyFailureMessage(failure: CustomCertApplyFailure): String = when (failure.outcome) {
    HttpsCertReplaceResult.FAILED_CERT_REJECTED ->
        stringResource(R.string.custom_cert_failed_rejected)
    HttpsCertReplaceResult.FAILED_NOT_ONLINE ->
        stringResource(R.string.custom_cert_failed_not_online)
    else -> stringResource(R.string.custom_cert_failed, failure.detail ?: "")
}

/**
 * The outcome of an apply, which is a different kind of thing from the validation checks above it —
 * hence a card rather than another [CheckRow]. It also has to carry more text than a check detail, so
 * it needs the room.
 */
@Composable
private fun ApplyFailureCard(message: String) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    Icons.Filled.Error,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    text = stringResource(R.string.custom_cert_apply_failed_title),
                    style = MaterialTheme.typography.titleSmall,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(text = message, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/**
 * Links to the wiki page for this feature, following the `wiki_url` + relative path convention.
 *
 * Deliberately an ordinary preference row rather than a button: it is a secondary action sitting just
 * above "Apply certificate", and a second filled button competes with — and when Apply is disabled,
 * visually outranks — the primary one.
 */
@Composable
private fun HelpRow() {
    val context = LocalContext.current
    val url = stringResource(R.string.wiki_url) + CUSTOM_CERT_WIKI_PATH
    Preference(
        title = { Text(stringResource(R.string.generic_help)) },
        summary = { Text(stringResource(R.string.wiki_open_setup_guide)) },
        icon = {
            Icon(
                Icons.AutoMirrored.Filled.HelpOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        onClick = {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
            } catch (_: ActivityNotFoundException) {
                toast(context, R.string.no_app_to_open_link)
            }
        },
    )
}

private fun readPicked(context: Context, uri: Uri?): Pair<String, ByteArray>? {
    if (uri == null) {
        return null
    }
    return try {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        if (bytes == null) {
            toast(context, R.string.custom_cert_read_failed)
            null
        } else if (bytes.size > MAX_PEM_BYTES) {
            toast(context, R.string.custom_cert_file_too_large)
            null
        } else {
            (queryDisplayName(context, uri) ?: "selected file") to bytes
        }
    } catch (_: Exception) {
        toast(context, R.string.custom_cert_read_failed)
        null
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    return context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) cursor.getString(index) else null
            } else {
                null
            }
        }
}

private fun toast(context: Context, resId: Int) {
    Toast.makeText(context.applicationContext, resId, Toast.LENGTH_LONG).show()
}
