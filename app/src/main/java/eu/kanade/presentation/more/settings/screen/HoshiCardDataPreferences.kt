package eu.kanade.presentation.more.settings.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import chimahon.hoshi.HoshiCardData
import chimahon.hoshi.HoshiCardInstallState
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.tachiyomi.hoshi.HoshiOmakaseSetup
import hoshi.card.setup.HoshiCardInstallStep
import kotlinx.collections.immutable.persistentListOf
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Composable
internal fun HoshiOmakaseDialog(
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Hoshi Omakase Setup") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Set up a complete Japanese Anki mining workflow in one tap. Enabling this will:",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "• Install starter Japanese dictionaries & offline word audio\n" +
                        "• Download the Hoshi enrichment pack & on-device sentence pitch model\n" +
                        "• Create the Hoshi note type in AnkiDroid and configure your default mining profile (existing decks/mappings are never overwritten)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("Enable Omakase")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
internal fun hoshiOmakaseGroup(): Preference.PreferenceGroup {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val enabled by HoshiOmakaseSetup.enabled.collectAsState()
    val running by HoshiOmakaseSetup.running.collectAsState()
    val statusMessage by HoshiOmakaseSetup.statusMessage.collectAsState()
    var showDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        HoshiOmakaseSetup.isEnabled()
    }

    if (showDialog) {
        HoshiOmakaseDialog(
            onDismiss = { showDialog = false },
            onConfirm = {
                showDialog = false
                HoshiOmakaseSetup.enableAndRun(context, scope)
            },
        )
    }

    val subtitle = when {
        running -> statusMessage ?: "Setting up Hoshi Omakase…"
        statusMessage != null -> statusMessage!!
        enabled -> "Enabled — tap to re-run or sync starter dictionaries, Hoshi data, and Anki note type"
        else -> "Optional one-tap Japanese mining setup (dictionaries, pitch/enrichment pack, and Hoshi note type). Tap to preview."
    }

    return Preference.PreferenceGroup(
        title = "Hoshi Omakase Setup",
        preferenceItems = persistentListOf(
            Preference.PreferenceItem.TextPreference(
                title = if (enabled) "Re-run Hoshi Omakase setup" else "Set up Hoshi Omakase",
                subtitle = subtitle,
                enabled = !running,
                onClick = { showDialog = true },
            ),
        ),
    )
}

/**
 * Settings → Anki: installs and updates the data behind the Hoshi note type's enriched fields
 * (enrichment pack and sentence pitch model) from the build's setup server.
 */
@Composable
internal fun hoshiCardDataGroup(): Preference.PreferenceGroup {
    val data = remember { Injekt.get<HoshiCardData>() }
    val installState by data.installState.collectAsState()
    val packInfo by data.packInfo.collectAsState()
    val sentenceModelInstalled by data.sentenceModelInstalled.collectAsState()
    val packShared by data.packSharedFromHoshiReader.collectAsState()
    val sentenceShared by data.sentenceModelSharedFromHoshiReader.collectAsState()

    val installed = packInfo != null && sentenceModelInstalled
    val allShared = packShared && sentenceShared && installed
    val running = installState is HoshiCardInstallState.Running
    val status = listOf(
        packInfo?.let {
            if (packShared) {
                stringResource(MR.strings.pref_hoshi_card_data_pack_shared, it.entries.toString(), it.builtAt)
            } else {
                stringResource(MR.strings.pref_hoshi_card_data_pack_installed, it.entries.toString(), it.builtAt)
            }
        } ?: stringResource(MR.strings.pref_hoshi_card_data_pack_missing),
        when {
            sentenceShared && sentenceModelInstalled -> stringResource(MR.strings.pref_hoshi_card_data_sentence_shared)
            sentenceModelInstalled -> stringResource(MR.strings.pref_hoshi_card_data_sentence_installed)
            else -> stringResource(MR.strings.pref_hoshi_card_data_sentence_missing)
        },
    ).joinToString("\n")
    val progress = when (val state = installState) {
        HoshiCardInstallState.Idle -> null
        is HoshiCardInstallState.Running -> when (state.step) {
            null -> stringResource(MR.strings.pref_hoshi_card_data_reading_catalog)
            HoshiCardInstallStep.SentenceAccent, HoshiCardInstallStep.SentenceDictionary ->
                stringResource(MR.strings.pref_hoshi_card_data_downloading_sentence, state.percent)
            HoshiCardInstallStep.Pack -> stringResource(MR.strings.pref_hoshi_card_data_downloading_pack, state.percent)
        }
        HoshiCardInstallState.Done -> stringResource(MR.strings.pref_hoshi_card_data_done)
        is HoshiCardInstallState.Failed -> when (state.reason) {
            HoshiCardInstallState.Reason.Unavailable -> stringResource(MR.strings.pref_hoshi_card_data_unavailable)
            HoshiCardInstallState.Reason.Unreachable -> stringResource(MR.strings.pref_hoshi_card_data_error_unreachable)
            HoshiCardInstallState.Reason.Damaged -> stringResource(MR.strings.pref_hoshi_card_data_error_damaged)
            HoshiCardInstallState.Reason.Format -> stringResource(MR.strings.pref_hoshi_card_data_error_format)
        }
    }

    val action = if (allShared) {
        Preference.PreferenceItem.TextPreference(
            title = stringResource(MR.strings.pref_hoshi_card_data_shared_title),
            subtitle = status,
            onClick = data::refreshShared,
        )
    } else if (data.isAvailable) {
        Preference.PreferenceItem.TextPreference(
            title = if (installed) {
                stringResource(MR.strings.pref_hoshi_card_data_update)
            } else {
                stringResource(MR.strings.pref_hoshi_card_data_download)
            },
            subtitle = listOfNotNull(progress, status).joinToString("\n"),
            enabled = !running,
            onClick = data::startInstall,
        )
    } else {
        Preference.PreferenceItem.TextPreference(
            title = stringResource(MR.strings.pref_hoshi_card_data_download),
            subtitle = stringResource(MR.strings.pref_hoshi_card_data_unavailable),
            enabled = false,
        )
    }

    return Preference.PreferenceGroup(
        title = stringResource(MR.strings.pref_hoshi_card_data),
        preferenceItems = persistentListOf(
            Preference.PreferenceItem.InfoPreference(
                title = stringResource(MR.strings.pref_hoshi_card_data_summary),
            ),
            action,
        ),
    )
}
