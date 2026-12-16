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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
internal object HoshiOmakaseSetup {
    private const val TAG = "HoshiOmakaseSetup"
    private const val PREF_OMAKASE_ENABLED = "pref_hoshi_omakase_enabled"
    private const val PREF_OMAKASE_BANNER_DISMISSED = "pref_hoshi_omakase_banner_dismissed"
    private const val PREF_ANKI_AUTO_CONFIGURED = "pref_hoshi_omakase_anki_done"
    private const val PREF_DICTS_AUTO_CONFIGURED = "pref_hoshi_omakase_dicts_done"

    private val fontDownloadRunning = AtomicBoolean(false)
    private val cardDataBootstrapRunning = AtomicBoolean(false)
    private val dictsBootstrapRunning = AtomicBoolean(false)
    private val ankiConfigRunning = AtomicBoolean(false)

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _bannerDismissed = MutableStateFlow(false)
    val bannerDismissed: StateFlow<Boolean> = _bannerDismissed.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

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

    fun enableAndRun(context: Context, scope: CoroutineScope) {
        val store = Injekt.get<PreferenceStore>()
        store.getBoolean(PREF_OMAKASE_ENABLED, false).set(true)
        store.getBoolean(PREF_OMAKASE_BANNER_DISMISSED, false).set(true)
        store.getBoolean(PREF_ANKI_AUTO_CONFIGURED, false).set(false)
        store.getBoolean(PREF_DICTS_AUTO_CONFIGURED, false).set(false)
        _enabled.value = true
        _bannerDismissed.value = true

        val appContext = context.applicationContext
        scope.launch(Dispatchers.IO) {
            if (!_running.compareAndSet(false, true)) return@launch
            try {
                _statusMessage.value = "Linking Hoshi card data…"
                ensureHoshiCardData()
                _statusMessage.value = "Installing starter dictionaries & audio…"
                ensureCatalogDictionaries(appContext)
                _statusMessage.value = "Configuring Hoshi Anki note type…"
                ensureHoshiAnkiConfig(appContext)
                _statusMessage.value = "Hoshi Omakase setup complete"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Hoshi Omakase setup failed", e)
                _statusMessage.value = "Setup finished with warnings (check AnkiDroid permissions or network)"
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
        try {
            Injekt.get<HoshiCardData>().ensureAvailable()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Auto-setup of Hoshi card data failed", e)
        } finally {
            cardDataBootstrapRunning.set(false)
        }
    }

    /**
     * One-time first-run bootstrap of the default dictionaries and word-audio server listed in the
     * setup catalog (`setup.json`). Never overrides existing user-installed dictionaries or audio
     * sources.
     */
    private suspend fun ensureCatalogDictionaries(context: Context) {
        val preferenceStore = Injekt.get<PreferenceStore>()
        val donePref = preferenceStore.getBoolean(PREF_DICTS_AUTO_CONFIGURED, false)
        if (donePref.get()) return
        val cardData = Injekt.get<HoshiCardData>()
        if (!cardData.isAvailable) return
        if (!dictsBootstrapRunning.compareAndSet(false, true)) return
        try {
            if (donePref.get()) return
            val externalFiles = context.getExternalFilesDir(null) ?: return
            val dictionariesDir = File(externalFiles, "dictionaries")
            val existingNames = scanDictionaryNames(dictionariesDir).toSet()
            val manifest = cardData.fetchSetupManifest()

            manifest.audioServer?.let { server ->
                ensureCatalogAudioServer(server)
            }
            manifest.audio?.let { audioAsset ->
                ensureOfflineAudioDb(context, cardData, URL(cardData.catalogUrl), audioAsset)
            }

            if (manifest.dictionaries.isEmpty()) {
                donePref.set(true)
                return
            }

            if (!dictionariesDir.exists() && !dictionariesDir.mkdirs()) {
                Log.w(TAG, "Could not create dictionaries directory: ${dictionariesDir.absolutePath}")
                return
            }

            val baseUrl = URL(cardData.catalogUrl)
            val workDir = File(context.cacheDir, "hoshi_catalog_dicts").apply { mkdirs() }
            var allSucceeded = true
            var importedKanji = false

            for (asset in manifest.dictionaries) {
                if (asset.isInstalled(existingNames)) continue
                val imported = importCatalogDictionary(context, cardData, baseUrl, workDir, dictionariesDir, asset)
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
                Log.i(TAG, "Default catalog dictionaries bootstrap complete (${manifest.dictionaries.size} items)")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Auto-setup of catalog dictionaries failed (will retry on next foreground)", e)
        } finally {
            dictsBootstrapRunning.set(false)
        }
    }

    private fun importCatalogDictionary(
        context: Context,
        cardData: HoshiCardData,
        baseUrl: URL,
        workDir: File,
        dictionariesDir: File,
        asset: SetupAsset,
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
                onProgress = {},
            )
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
            if (HoshiSharedDataClient(context).audioUri() != null) return
            val prefs = Injekt.get<DictionaryPreferences>()
            if (prefs.wordAudioLocalUri().get().isNotBlank()) return
            val existingPath = prefs.wordAudioLocalPath().get()
            if (existingPath.isNotBlank() && File(existingPath).isFile && File(existingPath).length() > 0L) {
                prefs.wordAudioLocalEnabled().set(true)
                prefs.wordAudioEnabled().set(true)
                return
            }
            val audioDir = File(context.filesDir, "audio").apply { mkdirs() }
            val target = File(audioDir, "android.db")
            if (!target.isFile || target.length() != asset.size) {
                _statusMessage.value = "Downloading offline word audio…"
                downloadVerified(
                    url = URL(baseUrl, asset.file),
                    dest = target,
                    version = asset.installVersion,
                    size = asset.size,
                    expectedSha = asset.sha256,
                    openConnection = cardData::openSetupConnection,
                    onProgress = { pct ->
                        _statusMessage.value = "Downloading offline word audio ($pct%)…"
                    },
                )
            }
            prefs.wordAudioLocalPath().set(target.absolutePath)
            prefs.wordAudioLocalEnabled().set(true)
            prefs.wordAudioEnabled().set(true)
            Log.i(TAG, "Installed standalone offline word audio DB: ${target.absolutePath}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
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
                // Leave donePref false so we auto-configure as soon as AnkiDroid or AnkiConnect is ready.
                return
            }
            val modelName = bridge.ensureHoshiModelName()
            if (modelName.isBlank()) return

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
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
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
