package eu.kanade.tachiyomi.ui.dictionary

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.dp
import chimahon.anki.BingImageSearchSource
import chimahon.anki.ExampleSentence
import chimahon.anki.ExampleSentenceSource
import chimahon.anki.ImageCandidate
import chimahon.anki.ImageSearchSource
import chimahon.anki.LocalExampleSentenceSource
import chimahon.anki.MassifExampleSentenceSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import java.net.HttpURLConnection
import java.net.URL

/** The Picture picked in the options sheet, matching Hoshi Reader's `MineImageChoice`. */
internal sealed interface MineImageChoice {
    /** No picture. */
    data object None : MineImageChoice

    /** The book/manga/anime cover — only offered when the surface carries one. */
    data object Cover : MineImageChoice

    /** A Bing image at [url] (with CDN [fallbackUrl] if the original host blocks hotlinking). */
    data class Web(val url: String, val fallbackUrl: String? = null) : MineImageChoice

    /** The current page/frame/photo screenshot — only offered when the surface carries one. */
    data object Screenshot : MineImageChoice
}

internal data class MineWithOptionsUiState(
    val term: String = "",
    val loading: Boolean = false,
    val candidates: List<ExampleSentence> = emptyList(),
    val imageLoading: Boolean = false,
    val imageCandidates: List<ImageCandidate> = emptyList(),
)

private enum class MineStep { Sentence, Image }

/**
 * Bold range for the looked-up word in the current sentence, matching Hoshi Reader's
 * `inBookHighlights`.
 */
internal fun currentSentenceHighlights(
    sentence: String,
    matched: String,
    offset: Int?,
): List<IntRange> {
    if (matched.isBlank() || sentence.isBlank()) return emptyList()
    if (
        offset != null &&
        offset >= 0 &&
        offset + matched.length <= sentence.length &&
        sentence.regionMatches(offset, matched, 0, matched.length)
    ) {
        return listOf(offset until offset + matched.length)
    }
    val index = sentence.indexOf(matched)
    return if (index >= 0) listOf(index until index + matched.length) else emptyList()
}

/**
 * Two-step mining sheet identical to Hoshi Reader's `MineWithOptionsSheet`:
 * pick a sentence (bare term, current sentence if any, pack & Massif examples),
 * then pick an Image (None, optional Screenshot/Cover, and Bing image search results).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MineWithOptionsSheet(
    term: String,
    onConfirm: (selectedSentence: String?, image: MineImageChoice) -> Unit,
    onDismiss: () -> Unit,
    currentSentence: ExampleSentence? = null,
    screenshotLoader: (suspend () -> Bitmap?)? = null,
    coverLoader: (suspend () -> ByteArray?)? = null,
    exampleSentenceSource: ExampleSentenceSource = remember { MassifExampleSentenceSource() },
    localSentenceSource: LocalExampleSentenceSource = remember { LocalExampleSentenceSource.fromCurrentPack() },
    imageSearchSource: ImageSearchSource? = null,
) {
    val context = LocalContext.current
    val resolvedImageSource = imageSearchSource ?: remember(context) {
        BingImageSearchSource(context.applicationContext)
    }

    var state by remember(term) {
        mutableStateOf(MineWithOptionsUiState(term = term, loading = true, imageLoading = true))
    }

    LaunchedEffect(term) {
        state = MineWithOptionsUiState(term = term, loading = true, imageLoading = true)
        coroutineScope {
            launch {
                val local = loadOrEmpty {
                    withContext(Dispatchers.IO) { localSentenceSource.candidates(term) }
                }
                if (local.isNotEmpty()) {
                    state = state.copy(candidates = local)
                }
                val remote = loadOrEmpty { exampleSentenceSource.candidates(term) }
                val merged = local + remote.filter { sentence -> local.none { it.text == sentence.text } }
                state = state.copy(loading = false, candidates = merged)
            }
            launch {
                val images = loadOrEmpty { resolvedImageSource.candidates(term) }
                state = state.copy(imageLoading = false, imageCandidates = images)
            }
        }
    }

    // Prefetch thumbnails so the image step is instant.
    LaunchedEffect(state.imageCandidates) {
        val gate = Semaphore(THUMB_PREFETCH_CONCURRENCY)
        coroutineScope {
            state.imageCandidates.forEach { candidate ->
                launch { gate.withPermit { WebThumbBitmapCache.load(candidate.thumbUrl) } }
            }
        }
    }

    val termOption = term
        .takeIf { it.isNotBlank() }
        ?.let { ExampleSentence(it, listOf(0 until it.length)) }

    // One list = [term, in-book sentence?, ...pack & Massif examples].
    val options: List<MineOption> = buildList {
        if (termOption != null) add(MineOption.Term(termOption, term))
        if (currentSentence != null) add(MineOption.InBook(currentSentence))
        state.candidates.forEach { add(MineOption.Example(it)) }
    }
    // Default to the current sentence when present, else the term.
    val defaultIndex = if (currentSentence != null && termOption != null) 1 else 0
    var selectedOption by remember(term, currentSentence) { mutableStateOf(defaultIndex) }

    var step by remember(term) { mutableStateOf(MineStep.Sentence) }
    val offersScreenshot = screenshotLoader != null
    val offersCover = coverLoader != null
    // Default to screenshot, else cover, else None — matching Hoshi Reader.
    var imageChoice by remember(term, offersScreenshot, offersCover) {
        mutableStateOf<MineImageChoice>(
            when {
                offersScreenshot -> MineImageChoice.Screenshot
                offersCover -> MineImageChoice.Cover
                else -> MineImageChoice.None
            },
        )
    }

    val sheetContent: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .testTag("mine-with-options-sheet")
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(MR.strings.anki_add_to),
                style = MaterialTheme.typography.titleLarge,
            )

            // Title and the buttons row stay pinned; only this middle section scrolls, so the
            // buttons are always reachable however short the screen.
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (step == MineStep.Sentence) {
                    Text(
                        text = stringResource(MR.strings.mine_with_options_sentence_section),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Column(modifier = Modifier.selectableGroup()) {
                        options.forEachIndexed { index, option ->
                            SentenceOption(
                                testTag = "mine-with-options-candidate-$index",
                                selected = selectedOption == index,
                                onSelect = { selectedOption = index },
                            ) {
                                Text(
                                    text = option.display.annotated(),
                                    style = MaterialTheme.typography.bodyMedium
                                        .copy(localeList = JapaneseLocale),
                                )
                            }
                        }
                        if (state.loading) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CircularProgressIndicator()
                                Text(stringResource(MR.strings.mine_with_options_loading))
                            }
                        }
                    }
                } else {
                    Text(
                        text = stringResource(MR.strings.mine_with_options_image_section),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    ImageStep(
                        state = state,
                        screenshotLoader = screenshotLoader,
                        coverLoader = coverLoader,
                        selected = imageChoice,
                        onSelect = { imageChoice = it },
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                if (step == MineStep.Sentence) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.testTag("mine-with-options-cancel"),
                    ) {
                        Text(stringResource(MR.strings.action_cancel))
                    }
                    Button(
                        onClick = { step = MineStep.Image },
                        modifier = Modifier.testTag("mine-with-options-next"),
                    ) {
                        Text(stringResource(MR.strings.mine_with_options_next))
                    }
                } else {
                    TextButton(
                        onClick = { step = MineStep.Sentence },
                        modifier = Modifier.testTag("mine-with-options-back"),
                    ) {
                        Text(stringResource(MR.strings.mine_with_options_back))
                    }
                    Button(
                        onClick = { onConfirm(options.getOrNull(selectedOption)?.picked(), imageChoice) },
                        modifier = Modifier.testTag("mine-with-options-add"),
                    ) {
                        Text(stringResource(MR.strings.mine_with_options_add))
                    }
                }
            }
        }
    }

    if (context.findActivity() != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
            sheetContent()
        }
    } else {
        // Fallback for non-Activity WindowManager overlays (e.g. ScreenLookupOverlayController)
        // where opening a ModalBottomSheet Dialog would fail without an Activity window token.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.5f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    ),
                shape = BottomSheetDefaults.ExpandedShape,
                color = BottomSheetDefaults.ContainerColor,
                tonalElevation = BottomSheetDefaults.Elevation,
            ) {
                Column(
                    modifier = Modifier.navigationBarsPadding(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    BottomSheetDefaults.DragHandle()
                    sheetContent()
                }
            }
        }
    }
}

private const val IMAGE_GRID_COLUMNS = 3
private const val IMAGE_GRID_MAX_TILES = IMAGE_GRID_COLUMNS * 4
private const val THUMB_PREFETCH_CONCURRENCY = 4
private const val THUMB_CACHE_MAX_BYTES = 8 * 1024 * 1024
private val IMAGE_GRID_SPACING = 8.dp

@Composable
private fun ImageStep(
    state: MineWithOptionsUiState,
    screenshotLoader: (suspend () -> Bitmap?)?,
    coverLoader: (suspend () -> ByteArray?)?,
    selected: MineImageChoice,
    onSelect: (MineImageChoice) -> Unit,
) {
    ImageOptionRow(
        testTag = "mine-with-options-image-none",
        label = stringResource(MR.strings.mine_with_options_image_none),
        selected = selected == MineImageChoice.None,
        onSelect = { onSelect(MineImageChoice.None) },
    )
    val selectedUrl = (selected as? MineImageChoice.Web)?.url
    val coverDescription = stringResource(MR.strings.mine_with_options_image_cover)
    val screenshotDescription = stringResource(MR.strings.mine_with_options_image_screenshot)
    val leadingTiles = (if (screenshotLoader != null) 1 else 0) + (if (coverLoader != null) 1 else 0)
    val webImages = state.imageCandidates.take((IMAGE_GRID_MAX_TILES - leadingTiles).coerceAtLeast(0))

    val tiles: List<@Composable () -> Unit> = buildList {
        if (screenshotLoader != null) {
            add {
                Thumb(
                    cacheKey = screenshotLoader,
                    loadBitmap = {
                        runCatching { screenshotLoader()?.asImageBitmap() }.getOrNull()
                    },
                    contentDescription = screenshotDescription,
                    selected = selected == MineImageChoice.Screenshot,
                    onSelect = { onSelect(MineImageChoice.Screenshot) },
                    modifier = Modifier.testTag("mine-with-options-image-screenshot"),
                )
            }
        }
        if (coverLoader != null) {
            add {
                Thumb(
                    cacheKey = coverLoader,
                    loadBitmap = {
                        runCatching {
                            coverLoader()?.let { bytes ->
                                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                            }
                        }.getOrNull()
                    },
                    contentDescription = coverDescription,
                    selected = selected == MineImageChoice.Cover,
                    onSelect = { onSelect(MineImageChoice.Cover) },
                    modifier = Modifier.testTag("mine-with-options-image-cover"),
                )
            }
        }
        webImages.forEach { candidate ->
            add {
                Thumb(
                    cacheKey = candidate.thumbUrl,
                    cached = WebThumbBitmapCache.get(candidate.thumbUrl),
                    loadBitmap = { WebThumbBitmapCache.load(candidate.thumbUrl) },
                    contentDescription = candidate.title.ifBlank { candidate.fullUrl },
                    selected = selectedUrl == candidate.fullUrl,
                    onSelect = { onSelect(MineImageChoice.Web(candidate.fullUrl, candidate.thumbUrl)) },
                )
            }
        }
    }
    if (tiles.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(IMAGE_GRID_SPACING)) {
            tiles.chunked(IMAGE_GRID_COLUMNS).forEach { rowTiles ->
                Row(horizontalArrangement = Arrangement.spacedBy(IMAGE_GRID_SPACING)) {
                    rowTiles.forEach { tile ->
                        Box(modifier = Modifier.weight(1f)) { tile() }
                    }
                    repeat(IMAGE_GRID_COLUMNS - rowTiles.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
    if (state.imageLoading) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator()
            Text(stringResource(MR.strings.mine_with_options_image_loading))
        }
    } else if (state.imageCandidates.isEmpty() && screenshotLoader == null && coverLoader == null) {
        Text(
            text = stringResource(MR.strings.mine_with_options_no_images),
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun ImageOptionRow(
    testTag: String,
    label: String,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .testTag(testTag)
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onSelect, role = Role.RadioButton)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(label)
    }
}

private sealed interface ThumbState {
    data object Loading : ThumbState
    data class Loaded(val bitmap: ImageBitmap) : ThumbState
    data object Failed : ThumbState
}

@Composable
private fun Thumb(
    cacheKey: Any?,
    loadBitmap: suspend () -> ImageBitmap?,
    contentDescription: String,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    cached: ImageBitmap? = null,
    loading: Boolean = false,
) {
    val thumb by produceState<ThumbState>(
        cached?.let { ThumbState.Loaded(it) } ?: ThumbState.Loading,
        cacheKey,
    ) {
        if (cached == null && !loading) {
            value = withContext(Dispatchers.IO) {
                loadBitmap()?.let { ThumbState.Loaded(it) } ?: ThumbState.Failed
            }
        }
    }
    Box(
        modifier = modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(8.dp))
            .then(
                if (selected) {
                    Modifier.border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp))
                } else {
                    Modifier
                },
            )
            .clickable(onClick = onSelect),
        contentAlignment = Alignment.Center,
    ) {
        when (val s = thumb) {
            is ThumbState.Loaded -> Image(
                bitmap = s.bitmap,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
            )
            ThumbState.Loading -> CircularProgressIndicator(modifier = Modifier.size(20.dp))
            ThumbState.Failed -> Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            )
        }
    }
}

private object WebThumbBitmapCache {
    private val cache = object : LruCache<String, ImageBitmap>(THUMB_CACHE_MAX_BYTES) {
        override fun sizeOf(key: String, value: ImageBitmap): Int = value.asAndroidBitmap().byteCount
    }

    fun get(url: String): ImageBitmap? = synchronized(cache) { cache.get(url) }

    suspend fun load(url: String): ImageBitmap? = withContext(Dispatchers.IO) {
        get(url)?.let { return@withContext it }
        val bitmap = decodeUrlBitmap(url) ?: return@withContext null
        synchronized(cache) { cache.put(url, bitmap) }
        bitmap
    }
}

private fun decodeUrlBitmap(url: String): ImageBitmap? =
    runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5_000
            readTimeout = 10_000
            instanceFollowRedirects = true
        }
        try {
            conn.inputStream.use { BitmapFactory.decodeStream(it) }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()?.asImageBitmap()

@Composable
private fun SentenceOption(
    testTag: String,
    selected: Boolean,
    onSelect: () -> Unit,
    content: @Composable () -> Unit,
) {
    Row(
        modifier = Modifier
            .testTag(testTag)
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onSelect, role = Role.RadioButton)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        content()
    }
}

private val JapaneseLocale = LocaleList("ja")

/** One row of the combined list; [display] is rendered, [picked] is handed to onConfirm. */
private sealed interface MineOption {
    val display: ExampleSentence

    /** null keeps the current sentence (mine as-is); a string overrides the sentence. */
    fun picked(): String?

    /** The bare term — mines the word itself as the sentence. */
    data class Term(override val display: ExampleSentence, val term: String) : MineOption {
        override fun picked() = term
    }

    /** The current/in-book sentence — keeps the base context (real offset intact). */
    data class InBook(override val display: ExampleSentence) : MineOption {
        override fun picked(): String? = null
    }

    /** A pack or Massif example — overrides the sentence with the example text. */
    data class Example(override val display: ExampleSentence) : MineOption {
        override fun picked() = display.text
    }
}

/** Bolds the highlighted ranges (the matched word — conjugations included for Massif examples). */
private fun ExampleSentence.annotated(): AnnotatedString =
    buildAnnotatedString {
        append(text)
        val bold = SpanStyle(fontWeight = FontWeight.Bold)
        highlights.forEach { range ->
            val start = range.first.coerceIn(0, text.length)
            val end = (range.last + 1).coerceIn(start, text.length)
            if (start < end) addStyle(bold, start, end)
        }
    }

private suspend fun <T> loadOrEmpty(block: suspend () -> List<T>): List<T> =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyList()
    }

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
