package eu.kanade.presentation.reader.settings

import androidx.activity.compose.LocalActivity
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import chimahon.upscaler.HostAcceleratorClient
import chimahon.upscaler.UpscalerModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReaderSettingsScreenModel
import eu.kanade.tachiyomi.util.system.hasDisplayCutout
import tachiyomi.i18n.MR
import tachiyomi.i18n.sy.SYMR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.SettingsChipRow
import tachiyomi.presentation.core.components.SliderItem
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

private val themes = listOf(
    MR.strings.black_background to 1,
    MR.strings.gray_background to 2,
    MR.strings.white_background to 0,
    MR.strings.automatic_background to 3,
)

private val flashColors = listOf(
    MR.strings.pref_flash_style_black to ReaderPreferences.FlashColor.BLACK,
    MR.strings.pref_flash_style_white to ReaderPreferences.FlashColor.WHITE,
    MR.strings.pref_flash_style_white_black to ReaderPreferences.FlashColor.WHITE_BLACK,
)

private val upscalerModels = listOf(
    MR.strings.pref_image_upscaler_off to UpscalerModel.OFF,
    MR.strings.pref_image_upscaler_hoshi_resunet to UpscalerModel.HOSHI_RESUNET_2X,
    MR.strings.pref_image_upscaler_mangajanai to UpscalerModel.MANGAJANAI_1200P_2X,
    MR.strings.pref_image_upscaler_illustrationjanai to UpscalerModel.ILLUSTRATIONJANAI_V3_2X,
    MR.strings.pref_image_upscaler_mangajanai_span96 to UpscalerModel.MANGAJANAI_SPAN96_2X,
    MR.strings.pref_image_upscaler_mangajanai_span48 to UpscalerModel.MANGAJANAI_SPAN48_2X,
    MR.strings.pref_image_upscaler_animejanai to UpscalerModel.ANIMEJANAI_V3_SHARP_2X,
    MR.strings.pref_image_upscaler_realcugan to UpscalerModel.REALCUGAN_PRO_2X,
    MR.strings.pref_image_upscaler_realesrgan to UpscalerModel.REALESRGAN_ANIME_2X,
)

@Composable
internal fun GeneralPage(screenModel: ReaderSettingsScreenModel) {
    val readerTheme by screenModel.preferences.readerTheme().collectAsState()
    val upscalerModel by screenModel.preferences.imageUpscalerModel().collectAsState()

    val flashPageState by screenModel.preferences.flashOnPageChange().collectAsState()

    val flashMillisPref = screenModel.preferences.flashDurationMillis()
    val flashMillis by flashMillisPref.collectAsState()

    val flashDelayPref = screenModel.preferences.flashDelayMillis()
    val flashDelayMillis by flashDelayPref.collectAsState()

    val flashIntervalPref = screenModel.preferences.flashPageInterval()
    val flashInterval by flashIntervalPref.collectAsState()

    val flashColorPref = screenModel.preferences.flashColor()
    val flashColor by flashColorPref.collectAsState()

    SettingsChipRow(MR.strings.pref_reader_theme) {
        themes.map { (labelRes, value) ->
            FilterChip(
                selected = readerTheme == value,
                onClick = { screenModel.preferences.readerTheme().set(value) },
                label = { Text(stringResource(labelRes)) },
            )
        }
    }

    SettingsChipRow(MR.strings.pref_image_upscaler) {
        val context = LocalContext.current
        val isDesktopHost = remember { HostAcceleratorClient.isX86Environment() }
        var hostCaps by remember { mutableStateOf<HostAcceleratorClient.Capabilities?>(null) }
        LaunchedEffect(isDesktopHost) {
            if (isDesktopHost) {
                hostCaps = withContext(Dispatchers.IO) {
                    HostAcceleratorClient.init(context)
                    HostAcceleratorClient.capabilities()
                }
            }
        }
        val hostHoshiOnly = isDesktopHost &&
            hostCaps?.upscale == true &&
            hostCaps?.models == setOf(UpscalerModel.HOSHI_RESUNET_2X.name)
        val visibleModels = if (hostHoshiOnly) {
            upscalerModels.filter { (_, model) ->
                model == UpscalerModel.OFF || model == UpscalerModel.HOSHI_RESUNET_2X || model == upscalerModel
            }
        } else {
            upscalerModels
        }
        visibleModels.map { (labelRes, model) ->
            val label = if ((isDesktopHost || hostCaps?.upscale == true) && model == UpscalerModel.HOSHI_RESUNET_2X) {
                "Hoshi Kanji v5.1 Pro 2x (Host GPU)"
            } else {
                stringResource(labelRes)
            }
            FilterChip(
                selected = upscalerModel == model,
                onClick = { screenModel.preferences.imageUpscalerModel().set(model) },
                label = { Text(label) },
            )
        }
    }

    CheckboxItem(
        label = stringResource(MR.strings.pref_show_page_number),
        pref = screenModel.preferences.showPageNumber(),
    )

    // SY -->
    val forceHorizontalSeekbar by screenModel.preferences.forceHorizontalSeekbar().collectAsState()
    CheckboxItem(
        label = stringResource(SYMR.strings.pref_force_horz_seekbar),
        pref = screenModel.preferences.forceHorizontalSeekbar(),
    )

    if (!forceHorizontalSeekbar) {
        CheckboxItem(
            label = stringResource(SYMR.strings.pref_show_vert_seekbar_landscape),
            pref = screenModel.preferences.landscapeVerticalSeekbar(),
        )

        CheckboxItem(
            label = stringResource(SYMR.strings.pref_left_handed_vertical_seekbar),
            pref = screenModel.preferences.leftVerticalSeekbar(),
        )
    }
    // SY <--

    CheckboxItem(
        label = stringResource(MR.strings.pref_fullscreen),
        pref = screenModel.preferences.fullscreen(),
    )

    val isFullscreen by screenModel.preferences.fullscreen().collectAsState()
    if (LocalActivity.current?.hasDisplayCutout() == true && isFullscreen) {
        CheckboxItem(
            label = stringResource(MR.strings.pref_cutout_short),
            pref = screenModel.preferences.drawUnderCutout(),
        )
    }

    CheckboxItem(
        label = stringResource(MR.strings.pref_keep_screen_on),
        pref = screenModel.preferences.keepScreenOn(),
    )

    CheckboxItem(
        label = stringResource(MR.strings.pref_read_with_long_tap),
        pref = screenModel.preferences.readWithLongTap(),
    )

    CheckboxItem(
        label = stringResource(MR.strings.pref_show_ocr_outlines),
        pref = screenModel.preferences.ocrOutlineVisible(),
    )

    CheckboxItem(
        label = stringResource(MR.strings.pref_ocr_two_finger_gesture),
        pref = screenModel.preferences.ocrTwoFingerGestureEnabled(),
    )

    CheckboxItem(
        label = stringResource(MR.strings.pref_always_show_chapter_transition),
        pref = screenModel.preferences.alwaysShowChapterTransition(),
    )

    // SY -->
    /*CheckboxItem(
        label = stringResource(MR.strings.pref_page_transitions),
        pref = screenModel.preferences.pageTransitions(),
    ) SY <-- */

    CheckboxItem(
        label = stringResource(MR.strings.pref_flash_page),
        pref = screenModel.preferences.flashOnPageChange(),
    )

    if (flashPageState) {
        SliderItem(
            value = flashMillis / ReaderPreferences.MILLI_CONVERSION,
            valueRange = 1..15,
            label = stringResource(MR.strings.pref_flash_duration),
            valueString = stringResource(MR.strings.pref_flash_duration_summary, flashMillis),
            onChange = { flashMillisPref.set(it * ReaderPreferences.MILLI_CONVERSION) },
            pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        )
        SliderItem(
            value = flashDelayMillis / ReaderPreferences.MILLI_CONVERSION,
            valueRange = 0..10,
            label = stringResource(MR.strings.pref_flash_delay),
            valueString = stringResource(MR.strings.pref_flash_delay_summary, flashDelayMillis),
            onChange = { flashDelayPref.set(it * ReaderPreferences.MILLI_CONVERSION) },
            pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        )
        SliderItem(
            value = flashInterval,
            valueRange = 1..10,
            label = stringResource(MR.strings.pref_flash_page_interval),
            valueString = pluralStringResource(MR.plurals.pref_pages, flashInterval, flashInterval),
            onChange = {
                flashIntervalPref.set(it)
            },
            pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        )
        SettingsChipRow(MR.strings.pref_flash_with) {
            flashColors.map { (labelRes, value) ->
                FilterChip(
                    selected = flashColor == value,
                    onClick = { flashColorPref.set(value) },
                    label = { Text(stringResource(labelRes)) },
                )
            }
        }
    }

    CheckboxItem(
        label = stringResource(MR.strings.pref_flash_on_scroll),
        pref = screenModel.preferences.flashOnScroll(),
    )

    // SY -->
    CheckboxItem(
        label = stringResource(SYMR.strings.auto_webtoon_mode),
        pref = screenModel.preferences.useAutoWebtoon(),
    )
    // SY <--
}
