package eu.kanade.tachiyomi.hoshi

import android.content.Context
import android.util.Log
import chimahon.anki.AnkiDroidBridge
import chimahon.anki.HoshiPreset
import chimahon.anki.LapisPreset
import chimahon.hoshi.HoshiCardData
import chimahon.novel.data.FontManager
import com.yubyf.truetypeparser.TTFFile
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.ProgressListener
import eu.kanade.tachiyomi.ui.dictionary.DictionaryPreferences
import eu.kanade.tachiyomi.ui.player.utils.SubtitleFontResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import tachiyomi.core.common.preference.PreferenceStore
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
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
    private const val PREF_ANKI_AUTO_CONFIGURED = "pref_hoshi_omakase_anki_done"

    private val fontDownloadRunning = AtomicBoolean(false)
    private val cardDataBootstrapRunning = AtomicBoolean(false)
    private val ankiConfigRunning = AtomicBoolean(false)

    fun runOnAppCreate(context: Context, scope: CoroutineScope) {
        val appContext = context.applicationContext
        scope.launch(Dispatchers.IO) { ensureJapaneseSubtitleFont(appContext) }
        scope.launch(Dispatchers.IO) { ensureHoshiCardData() }
        scope.launch(Dispatchers.IO) { ensureHoshiAnkiConfig(appContext) }
    }

    fun runOnAppForeground(context: Context, scope: CoroutineScope) {
        val appContext = context.applicationContext
        scope.launch(Dispatchers.IO) {
            // Re-probe Hoshi Reader whenever Chimahon comes to the foreground so newly installed
            // or updated shared data is picked up immediately without restarting.
            try {
                Injekt.get<HoshiCardData>().refreshSharedBlocking()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Failed to refresh shared Hoshi card data", e)
            }
            ensureHoshiAnkiConfig(appContext)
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

    private suspend fun ensureHoshiAnkiConfig(context: Context) {
        val preferenceStore = Injekt.get<PreferenceStore>()
        val donePref = preferenceStore.getBoolean(PREF_ANKI_AUTO_CONFIGURED, false)
        if (donePref.get()) return
        if (!ankiConfigRunning.compareAndSet(false, true)) return
        try {
            if (donePref.get()) return
            val bridge = AnkiDroidBridge(context)
            if (!bridge.isAnkiDroidInstalled() || !bridge.hasPermission()) {
                // Leave donePref false so we auto-configure as soon as permission is granted.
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
                val nextModel = if (current.ankiModel.isBlank() || HoshiPreset.isHoshiModel(current.ankiModel)) {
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

    private suspend fun pickInitialDeck(bridge: AnkiDroidBridge): String {
        val decks = bridge.deckNames()
        decks.firstOrNull { it.equals("Default", ignoreCase = true) }?.let { return it }
        return bridge.ensureDefaultDeckName().ifBlank { decks.firstOrNull().orEmpty() }
    }
}
