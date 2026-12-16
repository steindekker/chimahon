package eu.kanade.presentation.more.settings.screen

import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.RemoveCircleOutline
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import cafe.adriel.voyager.core.screen.Screen
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.tachiyomi.R
import eu.kanade.tachiyomi.hoshi.HoshiOmakaseSetup
import eu.kanade.tachiyomi.hoshi.OmakaseOptions
import eu.kanade.tachiyomi.hoshi.OmakaseStep
import eu.kanade.tachiyomi.hoshi.OmakaseStepState

private const val ANKIDROID_PERMISSION = "com.ichi2.anki.permission.READ_WRITE_DATABASE"

object HoshiOmakaseScreen : Screen {

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current

        val running by HoshiOmakaseSetup.running.collectAsState()
        val enabled by HoshiOmakaseSetup.enabled.collectAsState()
        val stepStates by HoshiOmakaseSetup.stepStates.collectAsState()

        var includeDictionaries by remember { mutableStateOf(true) }
        var includeCardData by remember { mutableStateOf(true) }
        var includeAnki by remember { mutableStateOf(true) }
        var includeOfflineAudio by remember { mutableStateOf(true) }
        var pendingRunAfterPermission by remember { mutableStateOf(false) }

        val ankiPermissionLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
        ) {
            if (pendingRunAfterPermission) {
                pendingRunAfterPermission = false
                HoshiOmakaseSetup.enableAndRun(
                    context = context,
                    options = OmakaseOptions(
                        includeCardData = includeCardData,
                        includeDictionaries = includeDictionaries,
                        includeAnki = includeAnki,
                        includeOfflineAudio = includeOfflineAudio,
                    ),
                )
            } else {
                HoshiOmakaseSetup.retryAnkiConfig(context)
            }
        }

        fun hasAnkiDroidPermission(): Boolean =
            ContextCompat.checkSelfPermission(
                context,
                ANKIDROID_PERMISSION,
            ) == PackageManager.PERMISSION_GRANTED

        LaunchedEffect(Unit) {
            HoshiOmakaseSetup.isEnabled()
        }

        val hasStarted = running || stepStates.values.any { it !is OmakaseStepState.Idle }
        val mainStepsDone = !running && hasStarted && listOf(
            OmakaseStep.DICTIONARIES,
            OmakaseStep.CARD_DATA,
            OmakaseStep.ANKI,
        ).all { stepStates[it] !is OmakaseStepState.Running }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Hoshi Omakase Setup") },
                    navigationIcon = {
                        IconButton(onClick = { navigator.pop() }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = "Back",
                            )
                        }
                    },
                )
            },
            bottomBar = {
                Surface(tonalElevation = 3.dp) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (!hasStarted && !enabled) {
                            OutlinedButton(
                                onClick = { navigator.pop() },
                            ) {
                                Text("Skip")
                            }
                        }
                        Button(
                            modifier = Modifier.weight(1f),
                            enabled = !running && (includeDictionaries || includeCardData || includeAnki || includeOfflineAudio),
                            onClick = {
                                if (mainStepsDone) {
                                    navigator.pop()
                                } else if (includeAnki && !hasAnkiDroidPermission()) {
                                    pendingRunAfterPermission = true
                                    ankiPermissionLauncher.launch(ANKIDROID_PERMISSION)
                                } else {
                                    HoshiOmakaseSetup.enableAndRun(
                                        context = context,
                                        options = OmakaseOptions(
                                            includeCardData = includeCardData,
                                            includeDictionaries = includeDictionaries,
                                            includeAnki = includeAnki,
                                            includeOfflineAudio = includeOfflineAudio,
                                        ),
                                    )
                                }
                            },
                        ) {
                            Text(
                                when {
                                    running -> "Setting up…"
                                    mainStepsDone -> "Done"
                                    enabled -> "Run Omakase Setup"
                                    else -> "Start Omakase Setup"
                                },
                            )
                        }
                    }
                }
            },
        ) { paddingValues ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Set up a complete Japanese manga-mining workflow in one tap.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // Example Hoshi Anki card preview
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "Example card mined from manga",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Image(
                            painter = painterResource(id = R.drawable.hoshi_omakase_card_preview),
                            contentDescription = "Example Hoshi Anki card",
                            contentScale = ContentScale.FillWidth,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp)),
                        )
                    }
                }

                OmakaseStepRow(
                    title = "Starter Japanese Dictionaries",
                    description = "Installs monolingual + bilingual dictionaries and online word audio",
                    checked = includeDictionaries,
                    onCheckedChange = { includeDictionaries = it },
                    showCheckbox = !hasStarted,
                    state = stepStates[OmakaseStep.DICTIONARIES] ?: OmakaseStepState.Idle,
                )

                OmakaseStepRow(
                    title = "Pitch Accent & Enrichment Pack",
                    description = "On-device sentence pitch coloring, pitch graphs, and example sentences",
                    checked = includeCardData,
                    onCheckedChange = { includeCardData = it },
                    showCheckbox = !hasStarted,
                    state = stepStates[OmakaseStep.CARD_DATA] ?: OmakaseStepState.Idle,
                )

                OmakaseStepRow(
                    title = "Hoshi Anki Note Type",
                    description = "Creates the Hoshi note type and configures your mining profile without touching existing decks",
                    checked = includeAnki,
                    onCheckedChange = { includeAnki = it },
                    showCheckbox = !hasStarted,
                    state = stepStates[OmakaseStep.ANKI] ?: OmakaseStepState.Idle,
                    onClick = if (hasStarted && stepStates[OmakaseStep.ANKI] is OmakaseStepState.Skipped) {
                        {
                            pendingRunAfterPermission = false
                            ankiPermissionLauncher.launch(ANKIDROID_PERMISSION)
                        }
                    } else {
                        null
                    },
                )

                OmakaseStepRow(
                    title = "Offline Word Audio (Background)",
                    description = "Downloads the offline pronunciation database in the background after setup finishes",
                    checked = includeOfflineAudio,
                    onCheckedChange = { includeOfflineAudio = it },
                    showCheckbox = !hasStarted,
                    state = stepStates[OmakaseStep.OFFLINE_AUDIO] ?: OmakaseStepState.Idle,
                )

                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun OmakaseStepRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    showCheckbox: Boolean,
    state: OmakaseStepState,
    onClick: (() -> Unit)? = null,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (showCheckbox) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = onCheckedChange,
                    )
                } else {
                    when (state) {
                        is OmakaseStepState.Idle -> Icon(
                            imageVector = Icons.Outlined.RemoveCircleOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(24.dp),
                        )
                        is OmakaseStepState.Running -> CircularProgressIndicator(
                            modifier = Modifier.size(22.dp),
                            strokeWidth = 2.5.dp,
                        )
                        is OmakaseStepState.Done -> Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(24.dp),
                        )
                        is OmakaseStepState.Skipped -> Icon(
                            imageVector = Icons.Outlined.RemoveCircleOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(24.dp),
                        )
                        is OmakaseStepState.Failed -> Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    val subtitle = when (state) {
                        is OmakaseStepState.Idle -> description
                        is OmakaseStepState.Running -> state.detail
                        is OmakaseStepState.Done -> state.detail
                        is OmakaseStepState.Skipped -> state.detail
                        is OmakaseStepState.Failed -> state.detail
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state is OmakaseStepState.Failed) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }
            if (state is OmakaseStepState.Running) {
                val p = state.progress
                if (p != null) {
                    LinearProgressIndicator(
                        progress = { p },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }
    }
}
