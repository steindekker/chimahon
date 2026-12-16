package eu.kanade.tachiyomi.hoshi

import android.content.Context
import android.util.Log
import chimahon.HoshiDicts
import chimahon.anki.AnkiBridgeFactory
import chimahon.anki.AnkiCardBridge
import chimahon.anki.HoshiPreset
import chimahon.anki.LapisPreset
import chimahon.audio.WordAudioSource
import chimahon.dictionary.DictionaryCommitter
import chimahon.dictionary.detectedTypes
import chimahon.dictionary.scanDictionaryNames
import chimahon.hoshi.HoshiCardData
import chimahon.hoshi.HoshiSharedDataClient
import chimahon.novel.data.FontManager
import com.yubyf.truetypeparser.TTFFile
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.ProgressListener
import eu.kanade.tachiyomi.ui.dictionary.DictionaryPreferences
import eu.kanade.tachiyomi.ui.player.utils.SubtitleFontResolver
import hoshi.card.setup.SetupAsset
import hoshi.card.setup.SetupAudioServer
import hoshi.card.setup.downloadVerified
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import tachiyomi.core.common.preference.PreferenceStore
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Zero-configuration "omakase" first-run bootstrap for the Hoshi suite fork of Chimahon:
 *
 * 1. Auto-fetches a dedicated Japanese subtitle font (`NotoSansCJKjp-Regular.otf`) into
 *    `files/fonts/` in the background so mpv/libass and the font picker always have crisp Japanese
 *    glyphs even on devices without system CJK JP fonts.
 * 2. Refreshes Hoshi Reader's signature-protected shared ContentProvider (opening its enrichment
 *    pack, sentence pitch model, and local audio DB in place with zero copying), and automatically
 *    pulls missing `hoshi-card` data from the setup server when Hoshi Reader is not installed.
 * 3. Auto-configures the Hoshi Anki note type and initial mining profile once AnkiDroid permission
 *    is available, without overriding any user-configured decks, models, or mappings.
 */
internal enum class OmakaseStep {
    CARD_DATA,
    DICTIONARIES,
    ANKI,
    OFFLINE_AUDIO,
}

internal sealed interface OmakaseStepState {
    data object Idle : OmakaseStepState
    data class Running(val detail: String, val progress: Float? = null) : OmakaseStepState
    data class Done(val detail: String) : OmakaseStepState
    data class Skipped(val detail: String) : OmakaseStepState
    data class Failed(val detail: String) : OmakaseStepState
}

internal data class OmakaseOptions(
    val includeCardData: Boolean = true,
    val includeDictionaries: Boolean = true,
    val includeAnki: Boolean = true,
    val includeOfflineAudio: Boolean = true,
)

internal object HoshiOmakaseSetup {
    private const val TAG = "HoshiOmakaseSetup"
    private const val PREF_OMAKASE_ENABLED = "pref_hoshi_omakase_enabled"
    private const val PREF_OMAKASE_BANNER_DISMISSED = "pref_hoshi_omakase_banner_dismissed"
    private const val PREF_ANKI_AUTO_CONFIGURED = "pref_hoshi_omakase_anki_done"
    private const val PREF_DICTS_AUTO_CONFIGURED = "pref_hoshi_omakase_dicts_done"

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val fontDownloadRunning = AtomicBoolean(false)
    private val cardDataBootstrapRunning = AtomicBoolean(false)
    private val dictsBootstrapRunning = AtomicBoolean(false)
    private val audioDbBootstrapRunning = AtomicBoolean(false)
    private val ankiConfigRunning = AtomicBoolean(false)

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _bannerDismissed = MutableStateFlow(false)
    val bannerDismissed: StateFlow<Boolean> = _bannerDismissed.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _audioStatusMessage = MutableStateFlow<String?>(null)
    val audioStatusMessage: StateFlow<String?> = _audioStatusMessage.asStateFlow()

    private val _stepStates = MutableStateFlow<Map<OmakaseStep, OmakaseStepState>>(
        OmakaseStep.entries.associateWith { OmakaseStepState.Idle },
    )
    val stepStates: StateFlow<Map<OmakaseStep, OmakaseStepState>> = _stepStates.asStateFlow()

    private fun updateStep(step: OmakaseStep, state: OmakaseStepState) {
        _stepStates.update { it + (step to state) }
    }

    private fun syncPrefs(): Boolean {
        val store = Injekt.get<PreferenceStore>()
        val isEnabled = store.getBoolean(PREF_OMAKASE_ENABLED, false).get()
        val isDismissed = store.getBoolean(PREF_OMAKASE_BANNER_DISMISSED, false).get()
        _enabled.value = isEnabled
        _bannerDismissed.value = isDismissed
        return isEnabled
    }

    fun isEnabled(): Boolean = syncPrefs()

    fun dismissBanner() {
        Injekt.get<PreferenceStore>().getBoolean(PREF_OMAKASE_BANNER_DISMISSED, false).set(true)
        _bannerDismissed.value = true
    }

    fun retryAnkiConfig(context: Context) {
        val store = Injekt.get<PreferenceStore>()
        store.getBoolean(PREF_ANKI_AUTO_CONFIGURED, false).set(false)
        val appContext = context.applicationContext
        appScope.launch {
            updateStep(OmakaseStep.ANKI, OmakaseStepState.Running("Configuring Hoshi note type…"))
            ensureHoshiAnkiConfig(appContext)
        }
    }

    fun enableAndRun(
        context: Context,
        options: OmakaseOptions = OmakaseOptions(),
    ) {
        val store = Injekt.get<PreferenceStore>()
        store.getBoolean(PREF_OMAKASE_ENABLED, false).set(true)
        store.getBoolean(PREF_OMAKASE_BANNER_DISMISSED, false).set(true)
        if (options.includeAnki) {
            store.getBoolean(PREF_ANKI_AUTO_CONFIGURED, false).set(false)
        }
        if (options.includeDictionaries) {
            store.getBoolean(PREF_DICTS_AUTO_CONFIGURED, false).set(false)
        }
        _enabled.value = true
        _bannerDismissed.value = true

        val appContext = context.applicationContext
        // Run on app-lifetime scope so leaving the setup screen never cancels setup.
        appScope.launch {
            if (!_running.compareAndSet(false, true)) return@launch
            try {
                _statusMessage.value = "Running Hoshi Omakase setup…"
                updateStep(
                    OmakaseStep.CARD_DATA,
                    if (options.includeCardData) OmakaseStepState.Running("Starting…") else OmakaseStepState.Skipped("Skipped"),
                )
                updateStep(
                    OmakaseStep.DICTIONARIES,
                    if (options.includeDictionaries) OmakaseStepState.Running("Starting…") else OmakaseStepState.Skipped("Skipped"),
                )
                updateStep(
                    OmakaseStep.ANKI,
                    if (options.includeAnki) OmakaseStepState.Running("Checking Anki…") else OmakaseStepState.Skipped("Skipped"),
                )
                updateStep(
                    OmakaseStep.OFFLINE_AUDIO,
                    if (options.includeOfflineAudio) OmakaseStepState.Idle else OmakaseStepState.Skipped("Skipped"),
                )

                var audioAsset: SetupAsset? = null
                coroutineScope {
                    if (options.includeCardData) {
                        launch { ensureHoshiCardData() }
                    }
                    if (options.includeDictionaries) {
                        launch {
                            audioAsset = ensureCatalogDictionaries(appContext)
                        }
                    } else if (options.includeOfflineAudio) {
                        launch {
                            val cardData = Injekt.get<HoshiCardData>()
                            if (cardData.isAvailable) {
                                audioAsset = runCatching { cardData.fetchSetupManifest().audio }.getOrNull()
                            }
                        }
                    }
                    if (options.includeAnki) {
                        launch { ensureHoshiAnkiConfig(appContext) }
                    }
                }

                _statusMessage.value = "Hoshi Omakase setup complete"
                if (options.includeOfflineAudio) {
                    val asset = audioAsset
                    if (asset != null) {
                        launchOfflineAudioBackground(appContext, asset)
                    } else {
                        updateStep(OmakaseStep.OFFLINE_AUDIO, OmakaseStepState.Skipped("No offline audio in catalog"))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Hoshi Omakase setup failed", e)
                _statusMessage.value = "Setup finished with warnings"
            } finally {
                _running.value = false
            }
        }
    }

    fun runOnAppCreate(context: Context, scope: CoroutineScope) {
        val appContext = context.applicationContext
        scope.launch(Dispatchers.IO) { ensureJapaneseSubtitleFont(appContext) }
        if (!syncPrefs()) return
        scope.launch(Dispatchers.IO) { ensureHoshiCardData() }
        scope.launch(Dispatchers.IO) { ensureCatalogDictionaries(appContext) }
        scope.launch(Dispatchers.IO) { ensureHoshiAnkiConfig(appContext) }
    }

    fun runOnAppForeground(context: Context, scope: CoroutineScope) {
        val appContext = context.applicationContext
        scope.launch(Dispatchers.IO) {
            val omakaseEnabled = syncPrefs()
            val activeUsesHoshi = runCatching {
                HoshiPreset.isHoshiModel(Injekt.get<DictionaryPreferences>().profileStore.getActiveProfile().ankiModel)
            }.getOrDefault(false)
            if (omakaseEnabled || activeUsesHoshi) {
                // Re-probe Hoshi Reader whenever Chimahon comes to the foreground so newly installed
                // or updated shared data is picked up immediately without restarting.
                try {
                    Injekt.get<HoshiCardData>().refreshSharedBlocking()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to refresh shared Hoshi card data", e)
                }
            }
            if (omakaseEnabled) {
                ensureCatalogDictionaries(appContext)
                ensureHoshiAnkiConfig(appContext)
            }
            if (!FontManager.hasDefaultJpSubtitleFont(appContext)) {
                ensureJapaneseSubtitleFont(appContext)
            }
        }
    }

    private fun ensureJapaneseSubtitleFont(context: Context) {
        if (FontManager.hasDefaultJpSubtitleFont(context)) return
        if (!fontDownloadRunning.compareAndSet(false, true)) return
        try {
            if (FontManager.hasDefaultJpSubtitleFont(context)) return
            val target = FontManager.getDefaultJpSubtitleFontFile(context)
            val temp = File(target.parentFile, "${target.name}.tmp")
            Log.i(TAG, "Auto-fetching Japanese subtitle font to ${target.absolutePath}")
            Injekt.get<NetworkHelper>().downloadFileWithResume(
                url = FontManager.DEFAULT_JP_SUBTITLE_FONT_URL,
                outputFile = temp,
                progressListener = object : ProgressListener {
                    override fun update(bytesRead: Long, contentLength: Long, done: Boolean) = Unit
                },
            )
            val valid = temp.isFile && temp.length() > 0L && runCatching {
                temp.inputStream().use { TTFFile.open(it).families.isNotEmpty() }
            }.getOrDefault(false)
            if (!valid) {
                temp.delete()
                Log.w(TAG, "Downloaded subtitle font failed validation")
                return
            }
            if (temp.renameTo(target)) {
                SubtitleFontResolver.invalidate()
                Log.i(TAG, "Installed Japanese subtitle font: ${target.name}")
            } else {
                temp.delete()
                Log.w(TAG, "Could not move downloaded subtitle font into place")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Auto-fetch of Japanese subtitle font failed (will retry on next start)", e)
        } finally {
            fontDownloadRunning.set(false)
        }
    }

    private suspend fun ensureHoshiCardData() {
        if (!cardDataBootstrapRunning.compareAndSet(false, true)) return
        val cardData = Injekt.get<HoshiCardData>()
        val progressJob = appScope.launch {
            cardData.installState.collect { state ->
                if (state is chimahon.hoshi.HoshiCardInstallState.Running) {
                    val msg = when (state.step) {
                        null -> "Reading catalog…"
                        hoshi.card.setup.HoshiCardInstallStep.SentenceAccent,
                        hoshi.card.setup.HoshiCardInstallStep.SentenceDictionary,
                        -> "Downloading sentence pitch model (${state.percent}%)…"
                        hoshi.card.setup.HoshiCardInstallStep.Pack ->
                            "Downloading enrichment pack (${state.percent}%)…"
                    }
                    _statusMessage.value = msg
                    updateStep(
                        OmakaseStep.CARD_DATA,
                        OmakaseStepState.Running(msg, state.percent.coerceIn(0, 100) / 100f),
                    )
                }
            }
        }
        try {
            updateStep(OmakaseStep.CARD_DATA, OmakaseStepState.Running("Checking enrichment pack & pitch model…"))
            cardData.ensureAvailable()
            if (cardData.packInfo.value != null && cardData.sentenceModelInstalled.value) {
                updateStep(OmakaseStep.CARD_DATA, OmakaseStepState.Done("Enrichment pack & pitch model ready"))
            } else if (!cardData.isAvailable) {
                updateStep(OmakaseStep.CARD_DATA, OmakaseStepState.Skipped("No setup server configured"))
            } else {
                updateStep(OmakaseStep.CARD_DATA, OmakaseStepState.Failed("Could not download card data"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Auto-setup of Hoshi card data failed", e)
            updateStep(OmakaseStep.CARD_DATA, OmakaseStepState.Failed(e.message ?: "Download failed"))
        } finally {
            progressJob.cancel()
            cardDataBootstrapRunning.set(false)
        }
    }

    /**
     * One-time first-run bootstrap of the default dictionaries and word-audio server listed in the
     * setup catalog (`setup.json`). Never overrides existing user-installed dictionaries or audio
     * sources.
     */
    private suspend fun ensureCatalogDictionaries(context: Context): SetupAsset? {
        val preferenceStore = Injekt.get<PreferenceStore>()
        val donePref = preferenceStore.getBoolean(PREF_DICTS_AUTO_CONFIGURED, false)
        if (donePref.get()) return null
        val cardData = Injekt.get<HoshiCardData>()
        if (!cardData.isAvailable) return null
        if (!dictsBootstrapRunning.compareAndSet(false, true)) return null
        return try {
            if (donePref.get()) return null
            val externalFiles = context.getExternalFilesDir(null) ?: return null
            val dictionariesDir = File(externalFiles, "dictionaries")
            val existingNames = scanDictionaryNames(dictionariesDir).toSet()
            val manifest = cardData.fetchSetupManifest()

            manifest.audioServer?.let { server ->
                ensureCatalogAudioServer(server)
            }

            if (manifest.dictionaries.isEmpty()) {
                donePref.set(true)
                return manifest.audio
            }

            if (!dictionariesDir.exists() && !dictionariesDir.mkdirs()) {
                Log.w(TAG, "Could not create dictionaries directory: ${dictionariesDir.absolutePath}")
                return manifest.audio
            }

            val baseUrl = URL(cardData.catalogUrl)
            val workDir = File(context.cacheDir, "hoshi_catalog_dicts").apply { mkdirs() }
            var allSucceeded = true
            var importedKanji = false

            val pending = manifest.dictionaries.filterNot { it.isInstalled(existingNames) }
            if (pending.isEmpty()) {
                updateStep(
                    OmakaseStep.DICTIONARIES,
                    OmakaseStepState.Done("All ${manifest.dictionaries.size} starter dictionaries ready"),
                )
            }
            for ((index, asset) in pending.withIndex()) {
                val label = asset.title.ifBlank { asset.file }
                val stepPrefix = "${index + 1}/${pending.size}: $label"
                _statusMessage.value = "Downloading $stepPrefix…"
                updateStep(
                    OmakaseStep.DICTIONARIES,
                    OmakaseStepState.Running("Downloading $stepPrefix…", index.toFloat() / pending.size.coerceAtLeast(1)),
                )
                val imported = importCatalogDictionary(
                    context, cardData, baseUrl, workDir, dictionariesDir, asset, stepPrefix, index, pending.size,
                )
                if (imported == null) {
                    allSucceeded = false
                } else if (imported.kanjiCount > 0) {
                    importedKanji = true
                }
            }

            if (importedKanji && !FontManager.hasKanjiStrokeFont(context)) {
                ensureKanjiStrokeFont(context)
            }

            if (allSucceeded) {
                workDir.deleteRecursively()
                donePref.set(true)
                updateStep(
                    OmakaseStep.DICTIONARIES,
                    OmakaseStepState.Done("${manifest.dictionaries.size} starter dictionaries installed"),
                )
                Log.i(TAG, "Default catalog dictionaries bootstrap complete (${manifest.dictionaries.size} items)")
            } else {
                updateStep(OmakaseStep.DICTIONARIES, OmakaseStepState.Failed("Some dictionaries failed to import"))
            }
            manifest.audio
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Auto-setup of catalog dictionaries failed (will retry on next foreground)", e)
            updateStep(OmakaseStep.DICTIONARIES, OmakaseStepState.Failed(e.message ?: "Download failed"))
            null
        } finally {
            dictsBootstrapRunning.set(false)
        }
    }

    private fun launchOfflineAudioBackground(context: Context, asset: SetupAsset) {
        if (!audioDbBootstrapRunning.compareAndSet(false, true)) return
        val cardData = Injekt.get<HoshiCardData>()
        if (!cardData.isAvailable) {
            audioDbBootstrapRunning.set(false)
            return
        }
        val appContext = context.applicationContext
        appScope.launch {
            try {
                ensureOfflineAudioDb(appContext, cardData, URL(cardData.catalogUrl), asset)
            } finally {
                audioDbBootstrapRunning.set(false)
            }
        }
    }

    private fun importCatalogDictionary(
        context: Context,
        cardData: HoshiCardData,
        baseUrl: URL,
        workDir: File,
        dictionariesDir: File,
        asset: SetupAsset,
        stepPrefix: String = asset.title.ifBlank { asset.file },
        index: Int = 0,
        total: Int = 1,
    ): chimahon.ImportResult? {
        val zipFile = File(workDir, asset.file)
        val tempImportDir = File(workDir, "import_${asset.id.ifBlank { asset.file }}_${System.currentTimeMillis()}")
        return try {
            Log.i(TAG, "Downloading default dictionary ${asset.title.ifBlank { asset.file }} (${asset.size} bytes)")
            downloadVerified(
                url = URL(baseUrl, asset.file),
                dest = zipFile,
                version = asset.installVersion,
                size = asset.size,
                expectedSha = asset.sha256,
                openConnection = cardData::openSetupConnection,
                onProgress = { pct ->
                    val overall = (index + pct / 100f) / total.coerceAtLeast(1)
                    _statusMessage.value = "Downloading $stepPrefix ($pct%)…"
                    updateStep(OmakaseStep.DICTIONARIES, OmakaseStepState.Running("Downloading $stepPrefix ($pct%)…", overall))
                },
            )
            _statusMessage.value = "Importing $stepPrefix…"
            updateStep(OmakaseStep.DICTIONARIES, OmakaseStepState.Running("Importing $stepPrefix…"))
            tempImportDir.mkdirs()
            val result = HoshiDicts.importDictionary(
                zipPath = zipFile.absolutePath,
                outputDir = tempImportDir.absolutePath,
            )
            if (!result.success) {
                Log.w(TAG, "Failed to import catalog dictionary ${asset.file}: ${result.title}")
                return null
            }
            val importedDir = tempImportDir.listFiles()?.firstOrNull { it.isDirectory } ?: return null
            val title = result.title.ifBlank { asset.title.ifBlank { importedDir.name } }
            val types = result.detectedTypes()
            if (types.isEmpty()) {
                Log.w(TAG, "Catalog dictionary ${asset.file} had no recognizable entry types")
                return null
            }
            val report = DictionaryCommitter.commit(importedDir, dictionariesDir, title, types)
            Log.i(TAG, "Imported default dictionary '$title' (${report.types.joinToString { it.dirName }})")

            val prefs = Injekt.get<DictionaryPreferences>()
            val profile = prefs.profileStore.getActiveProfile()
            val orderList = profile.dictionaryOrder.filter { it.isNotBlank() }
            if (title !in orderList) {
                prefs.profileStore.updateProfile(
                    profile.copy(
                        dictionaryOrder = orderList + title,
                        enabledDictionaries = if (profile.enabledDictionaries.isNotEmpty()) {
                            profile.enabledDictionaries + title
                        } else {
                            profile.enabledDictionaries
                        },
                    ),
                )
            }
            zipFile.delete()
            File(workDir, "${zipFile.name}.version").delete()
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Error importing catalog dictionary ${asset.file}", e)
            null
        } finally {
            tempImportDir.deleteRecursively()
        }
    }

    private fun ensureKanjiStrokeFont(context: Context) {
        try {
            val fontFile = FontManager.getKanjiStrokeFontFile(context)
            Injekt.get<NetworkHelper>().downloadFileWithResume(
                url = FontManager.KANJI_STROKE_FONT_URL,
                outputFile = fontFile,
                progressListener = object : ProgressListener {
                    override fun update(bytesRead: Long, contentLength: Long, done: Boolean) = Unit
                },
            )
            Log.i(TAG, "Installed kanji stroke font: ${fontFile.name}")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to download kanji stroke font", e)
        }
    }

    private fun ensureOfflineAudioDb(
        context: Context,
        cardData: HoshiCardData,
        baseUrl: URL,
        asset: SetupAsset,
    ) {
        try {
            // Silent disk-space nicety: if a sibling app already shares an offline audio DB, reuse it.
            if (HoshiSharedDataClient(context).audioUri() != null) {
                updateStep(OmakaseStep.OFFLINE_AUDIO, OmakaseStepState.Done("Offline word audio ready"))
                return
            }
            val prefs = Injekt.get<DictionaryPreferences>()
            if (prefs.wordAudioLocalUri().get().isNotBlank()) {
                updateStep(OmakaseStep.OFFLINE_AUDIO, OmakaseStepState.Done("Offline word audio ready"))
                return
            }
            val existingPath = prefs.wordAudioLocalPath().get()
            if (existingPath.isNotBlank() && File(existingPath).isFile && File(existingPath).length() > 0L) {
                prefs.wordAudioLocalEnabled().set(true)
                prefs.wordAudioEnabled().set(true)
                updateStep(OmakaseStep.OFFLINE_AUDIO, OmakaseStepState.Done("Offline word audio ready"))
                return
            }
            val audioDir = File(context.filesDir, "audio").apply { mkdirs() }
            val target = File(audioDir, "android.db")
            if (!target.isFile || target.length() != asset.size) {
                _audioStatusMessage.value = "Downloading offline word audio in background…"
                updateStep(OmakaseStep.OFFLINE_AUDIO, OmakaseStepState.Running("Downloading in background…", 0f))
                downloadVerified(
                    url = URL(baseUrl, asset.file),
                    dest = target,
                    version = asset.installVersion,
                    size = asset.size,
                    expectedSha = asset.sha256,
                    openConnection = cardData::openSetupConnection,
                    onProgress = { pct ->
                        _audioStatusMessage.value = "Downloading offline word audio in background ($pct%)…"
                        updateStep(
                            OmakaseStep.OFFLINE_AUDIO,
                            OmakaseStepState.Running("Downloading in background ($pct%)…", pct / 100f),
                        )
                    },
                )
            }
            prefs.wordAudioLocalPath().set(target.absolutePath)
            prefs.wordAudioLocalEnabled().set(true)
            prefs.wordAudioEnabled().set(true)
            _audioStatusMessage.value = null
            updateStep(OmakaseStep.OFFLINE_AUDIO, OmakaseStepState.Done("Offline word audio installed"))
            Log.i(TAG, "Installed standalone offline word audio DB: ${target.absolutePath}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _audioStatusMessage.value = null
            updateStep(OmakaseStep.OFFLINE_AUDIO, OmakaseStepState.Failed("Offline download failed (online audio active)"))
            Log.w(TAG, "Offline word audio DB download failed (online fallback remains active)", e)
        }
    }

    private fun ensureCatalogAudioServer(server: SetupAudioServer) {
        try {
            val prefs = Injekt.get<DictionaryPreferences>()
            val raw = prefs.wordAudioSources().get().trim()
            if (raw.isNotEmpty() && raw != "[]") return
            val sources = listOf(
                WordAudioSource(
                    id = "hoshi_catalog_audio",
                    name = server.name,
                    url = server.url,
                    isEnabled = true,
                    isDefault = true,
                    type = WordAudioSource.SourceType.ONLINE,
                ),
            )
            prefs.wordAudioSources().set(Json.encodeToString(sources))
            Log.i(TAG, "Auto-configured catalog word-audio server: ${server.name}")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to configure catalog audio server", e)
        }
    }

    private suspend fun ensureHoshiAnkiConfig(context: Context) {
        val preferenceStore = Injekt.get<PreferenceStore>()
        val donePref = preferenceStore.getBoolean(PREF_ANKI_AUTO_CONFIGURED, false)
        if (donePref.get()) return
        if (!ankiConfigRunning.compareAndSet(false, true)) return
        try {
            if (donePref.get()) return
            val bridge = AnkiBridgeFactory.create(context)
            if (!bridge.isAvailable() || !bridge.hasPermission()) {
                updateStep(OmakaseStep.ANKI, OmakaseStepState.Skipped("Grant AnkiDroid permission to auto-configure"))
                // Leave donePref false so we auto-configure as soon as AnkiDroid or AnkiConnect is ready.
                return
            }
            val modelName = bridge.ensureHoshiModelName()
            if (modelName.isBlank()) {
                updateStep(OmakaseStep.ANKI, OmakaseStepState.Failed("Could not create Hoshi note type"))
                return
            }

            val dictPrefs = Injekt.get<DictionaryPreferences>()
            val profileStore = dictPrefs.profileStore
            val current = profileStore.getActiveProfile()
            val isUnconfigured = !current.ankiEnabled && current.ankiDeck.isBlank()
            if (isUnconfigured) {
                val deck = pickInitialDeck(bridge)
                val nextModel = if (
                    current.ankiModel.isBlank() ||
                    HoshiPreset.isHoshiModel(current.ankiModel) ||
                    LapisPreset.isBundledModelName(current.ankiModel)
                ) {
                    HoshiPreset.MODEL_NAME
                } else {
                    current.ankiModel
                }
                val nextFieldMap = if (HoshiPreset.isHoshiModel(nextModel) &&
                    (LapisPreset.isBlankFieldMap(current.ankiFieldMap) || current.ankiFieldMap == LapisPreset.defaultFieldMapJson)
                ) {
                    HoshiPreset.defaultFieldMapJson
                } else {
                    current.ankiFieldMap
                }
                val nextTags = if (HoshiPreset.isHoshiModel(nextModel)) {
                    HoshiPreset.tagsFor(current.ankiTags)
                } else {
                    current.ankiTags
                }
                profileStore.updateProfile(
                    current.copy(
                        ankiEnabled = true,
                        ankiDeck = deck,
                        ankiModel = nextModel,
                        ankiFieldMap = nextFieldMap,
                        ankiTags = nextTags,
                    ),
                )
                Log.i(TAG, "Auto-configured Hoshi Anki profile (deck=$deck, model=$nextModel)")
            }
            donePref.set(true)
            updateStep(OmakaseStep.ANKI, OmakaseStepState.Done("Hoshi note type configured"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            updateStep(OmakaseStep.ANKI, OmakaseStepState.Failed(e.message ?: "Anki setup failed"))
            Log.w(TAG, "Auto-configuration of Hoshi Anki note type failed", e)
        } finally {
            ankiConfigRunning.set(false)
        }
    }

    private suspend fun pickInitialDeck(bridge: AnkiCardBridge): String {
        val decks = bridge.deckNames()
        decks.firstOrNull { it.equals("Default", ignoreCase = true) }?.let { return it }
        return bridge.ensureDefaultDeckName().ifBlank { decks.firstOrNull().orEmpty() }
    }
}
