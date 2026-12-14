package eu.kanade.tachiyomi.data.ocr

import android.app.Application
import android.graphics.Bitmap
import chimahon.ocr.BoundingBox
import chimahon.ocr.EngineLine
import chimahon.ocr.LensClient
import chimahon.ocr.MergeConfig
import chimahon.ocr.NormalizedBBox
import chimahon.ocr.OcrBitmapDecoder
import chimahon.ocr.OcrLanguage
import chimahon.ocr.OcrResult
import chimahon.ocr.OwOCRMerger
import chimahon.ocr.WritingDirection
import chimahon.ocr.processImageWithChunks
import chimahon.upscaler.HostAcceleratorClient
import chimahon.upscaler.MangaTextDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import logcat.LogPriority
import logcat.logcat
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class OcrEngineType {
    CLOUD,
    LOCAL,
    PADDLE,
    HAYAI,
    ;

    companion object {
        fun fromPreference(value: String): OcrEngineType {
            return when (value) {
                "local" -> LOCAL
                "paddle" -> PADDLE
                "hayai" -> HAYAI
                else -> CLOUD
            }
        }
    }
}

suspend fun recognizePage(
    bytes: ByteArray,
    language: OcrLanguage,
    engineType: OcrEngineType? = null,
): List<OcrResult> {
    val dictPrefs = Injekt.get<eu.kanade.tachiyomi.ui.dictionary.DictionaryPreferences>()
    val resolvedEngineType = engineType ?: OcrEngineType.fromPreference(dictPrefs.ocrEngine().get())

    if (resolvedEngineType == OcrEngineType.HAYAI) {
        val fullBitmap = try {
            OcrBitmapDecoder.decode(bytes)
        } catch (e: Exception) {
            logcat("OcrEngineSelector", LogPriority.WARN) { "hayai failed to decode page bytes: ${e.message}" }
            return emptyList()
        }
        return try {
            recognizePageWithHayai(fullBitmap, language)
        } finally {
            fullBitmap.recycle()
        }
    }

    if (resolvedEngineType == OcrEngineType.LOCAL) {
        val localOcrBridge = Injekt.get<LocalOcrBridge>()
        val modelDownloader = Injekt.get<ModelDownloader>()
        if (!modelDownloader.isDownloaded) {
            logcat("OcrEngineSelector", LogPriority.WARN) { "local selected but models not downloaded, triggering download" }
            modelDownloader.triggerDownload()
            return emptyList()
        }
        if (!localOcrBridge.isAvailable) return emptyList()
        if (!localOcrBridge.isInitialized) {
            localOcrBridge.init()
        }
        if (!localOcrBridge.isInitialized) {
            logcat("OcrEngineSelector", LogPriority.WARN) { "local engine failed to initialize" }
            return emptyList()
        }
        val result = processImageWithChunks(bytes, language) { chunk ->
            val lines = localOcrBridge.recognize(chunk.bitmap, language)
            chunk.bitmap.recycle()
            lines
        }
        if (result.isEmpty()) {
            logcat("OcrEngineSelector", LogPriority.WARN) { "local engine returned no results" }
            return emptyList()
        }
        return result
    }

    if (resolvedEngineType == OcrEngineType.PADDLE) {
        val paddleOcrBridge = Injekt.get<PaddleOcrBridge>()
        val modelDownloader = Injekt.get<ModelDownloader>()
        if (!modelDownloader.isPaddleDownloaded) {
            logcat("OcrEngineSelector", LogPriority.WARN) { "paddle selected but models not downloaded, triggering download" }
            modelDownloader.triggerPaddleDownload()
            return emptyList()
        }
        if (!paddleOcrBridge.isAvailable) return emptyList()
        if (!paddleOcrBridge.isInitialized) {
            paddleOcrBridge.init()
        }
        if (!paddleOcrBridge.isInitialized) {
            logcat("OcrEngineSelector", LogPriority.WARN) { "paddle engine failed to initialize" }
            return emptyList()
        }
        val result = processImageWithChunks(bytes, language) { chunk ->
            val lines = paddleOcrBridge.recognize(chunk.bitmap, language)
            chunk.bitmap.recycle()
            lines
        }
        if (result.isEmpty()) {
            logcat("OcrEngineSelector", LogPriority.WARN) { "paddle engine returned no results" }
            return emptyList()
        }
        return result
    }

    val lensClient = Injekt.get<LensClient>()
    val debugResult = lensClient.getDebugOcrData(bytes = bytes, language = language)
    return debugResult.mergedResults
}

suspend fun recognizePage(
    bitmap: Bitmap,
    language: OcrLanguage,
    engineType: OcrEngineType? = null,
): List<OcrResult> {
    val dictPrefs = Injekt.get<eu.kanade.tachiyomi.ui.dictionary.DictionaryPreferences>()
    val resolvedEngineType = engineType ?: OcrEngineType.fromPreference(dictPrefs.ocrEngine().get())

    if (resolvedEngineType == OcrEngineType.HAYAI) {
        return recognizePageWithHayai(bitmap, language)
    }

    if (resolvedEngineType == OcrEngineType.LOCAL) {
        val localOcrBridge = Injekt.get<LocalOcrBridge>()
        val modelDownloader = Injekt.get<ModelDownloader>()
        if (!modelDownloader.isDownloaded) {
            logcat("OcrEngineSelector", LogPriority.WARN) { "local selected but models not downloaded, triggering download" }
            modelDownloader.triggerDownload()
            return emptyList()
        }
        if (!localOcrBridge.isAvailable) return emptyList()
        if (!localOcrBridge.isInitialized) {
            localOcrBridge.init()
        }
        if (!localOcrBridge.isInitialized) {
            logcat("OcrEngineSelector", LogPriority.WARN) { "local engine failed to initialize" }
            return emptyList()
        }
        val result = processImageWithChunks(bitmap, language) { chunk ->
            val lines = localOcrBridge.recognize(chunk.bitmap, language)
            if (chunk.bitmap !== bitmap) chunk.bitmap.recycle()
            lines
        }
        if (result.isEmpty()) {
            logcat("OcrEngineSelector", LogPriority.WARN) { "local engine returned no results" }
            return emptyList()
        }
        return result
    }

    if (resolvedEngineType == OcrEngineType.PADDLE) {
        val paddleOcrBridge = Injekt.get<PaddleOcrBridge>()
        val modelDownloader = Injekt.get<ModelDownloader>()
        if (!modelDownloader.isPaddleDownloaded) {
            logcat("OcrEngineSelector", LogPriority.WARN) { "paddle selected but models not downloaded, triggering download" }
            modelDownloader.triggerPaddleDownload()
            return emptyList()
        }
        if (!paddleOcrBridge.isAvailable) return emptyList()
        if (!paddleOcrBridge.isInitialized) {
            paddleOcrBridge.init()
        }
        if (!paddleOcrBridge.isInitialized) {
            logcat("OcrEngineSelector", LogPriority.WARN) { "paddle engine failed to initialize" }
            return emptyList()
        }
        val result = processImageWithChunks(bitmap, language) { chunk ->
            val lines = paddleOcrBridge.recognize(chunk.bitmap, language)
            if (chunk.bitmap !== bitmap) chunk.bitmap.recycle()
            lines
        }
        if (result.isEmpty()) {
            logcat("OcrEngineSelector", LogPriority.WARN) { "paddle engine returned no results" }
            return emptyList()
        }
        return result
    }

    val lensClient = Injekt.get<LensClient>()
    val debugResult = lensClient.getDebugOcrData(bitmap = bitmap, language = language)
    return debugResult.mergedResults
}

/**
 * Direct single-crop recognition with Hayai OCR v2.7 Supernova FP16 (no detector overhead).
 * Used for manual region rescan (`rescanOcrRegions`).
 */
suspend fun recognizeCropWithHayai(crop: Bitmap): List<OcrResult> {
    val hayaiBridge = Injekt.get<HayaiOcrBridge>()
    val modelDownloader = Injekt.get<ModelDownloader>()
    HostAcceleratorClient.init(Injekt.get<Application>())
    val hayaiReady = withContext(Dispatchers.IO) {
        HostAcceleratorClient.isAvailableForHayaiOcr() || modelDownloader.isHayaiDownloaded
    }
    if (!hayaiReady) {
        modelDownloader.triggerHayaiDownload()
        return emptyList()
    }
    if (!hayaiBridge.isAvailable) return emptyList()
    if (!hayaiBridge.isInitialized && !withContext(Dispatchers.IO) { hayaiBridge.init() }) return emptyList()

    val text = hayaiBridge.recognizeCrop(crop).trim()
    if (text.isEmpty()) return emptyList()
    val orientation = if (crop.height >= crop.width) "vertical" else "horizontal"
    val fullBox = BoundingBox(x = 0.0, y = 0.0, width = 1.0, height = 1.0)
    return listOf(
        OcrResult(
            text = text,
            tightBoundingBox = fullBox,
            isMerged = false,
            forcedOrientation = orientation,
            constituentBoxes = listOf(fullBox),
        ),
    )
}

/**
 * Full-page Hayai OCR v2.7 Supernova FP16 pipeline:
 * 1. Detect speech-bubble blocks & line geometries via Paddle (preferred) or Local Lens (fallback).
 * 2. Crop each merged speech bubble directly from the full-resolution (or 2x upscaled) bitmap
 *    with a 5% padding margin so edge strokes & dakuten are never clipped.
 * 3. Run adaptive bucket-batched Hayai FP16 recognition across all bubbles on the page.
 * 4. Distribute recognized text proportionally across each bubble's constituent line geometries
 *    so tap-to-lookup hit-testing and text overlays stay aligned.
 */
private suspend fun recognizePageWithHayai(
    fullBitmap: Bitmap,
    language: OcrLanguage,
): List<OcrResult> {
    val hayaiBridge = Injekt.get<HayaiOcrBridge>()
    val modelDownloader = Injekt.get<ModelDownloader>()
    val appContext = Injekt.get<Application>()
    HostAcceleratorClient.init(appContext)
    val hayaiReady = withContext(Dispatchers.IO) {
        HostAcceleratorClient.isAvailableForHayaiOcr() || modelDownloader.isHayaiDownloaded
    }
    if (!hayaiReady) {
        logcat("OcrEngineSelector", LogPriority.WARN) { "hayai selected but models not downloaded, triggering download" }
        modelDownloader.triggerHayaiDownload()
        return emptyList()
    }
    if (!hayaiBridge.isAvailable) return emptyList()
    if (!hayaiBridge.isInitialized && !withContext(Dispatchers.IO) { hayaiBridge.init() }) {
        logcat("OcrEngineSelector", LogPriority.WARN) { "hayai engine failed to initialize" }
        return emptyList()
    }

    // Step 1: Detect speech-bubble boxes.
    // Fast path: host GPU daemon or Vulkan/FP16 ncnn detect-only (skips Paddle's recognition pass).
    val detectorAvailable = withContext(Dispatchers.IO) {
        MangaTextDetector.isModelAvailable(appContext)
    }
    val detectedBlocks: List<OcrResult> = if (detectorAvailable) {
        val boxes = withContext(Dispatchers.IO) {
            MangaTextDetector.detectBoxes(appContext, fullBitmap)
        }
        if (boxes.isNotEmpty()) {
            val engineLines = boxes.map { b ->
                EngineLine(
                    text = "漢",
                    bbox = NormalizedBBox(
                        left = b.left,
                        top = b.top,
                        right = b.right,
                        bottom = b.bottom,
                    ),
                    writingDirection = if (b.isVertical) WritingDirection.TTB else WritingDirection.LTR,
                    language = language,
                )
            }
            OwOCRMerger.merge(
                engineLines,
                MergeConfig(
                    language = language,
                    furiganaFilter = false,
                    imageWidth = fullBitmap.width.toDouble(),
                    imageHeight = fullBitmap.height.toDouble(),
                ),
            )
        } else {
            emptyList()
        }
    } else when {
        modelDownloader.isPaddleDownloaded -> recognizePage(fullBitmap, language, engineType = OcrEngineType.PADDLE)
        modelDownloader.isDownloaded -> recognizePage(fullBitmap, language, engineType = OcrEngineType.LOCAL)
        else -> {
            logcat("OcrEngineSelector", LogPriority.WARN) {
                "hayai requires Paddle or Local OCR for full-page bubble detection; triggering Paddle download"
            }
            modelDownloader.triggerPaddleDownload()
            return emptyList()
        }
    }
    if (detectedBlocks.isEmpty()) return emptyList()

    // Step 2: Crop each bubble directly from the full-resolution (2x upscaled if available) bitmap.
    val imgW = fullBitmap.width
    val imgH = fullBitmap.height
    val crops = ArrayList<Bitmap>(detectedBlocks.size)
    val validIndices = ArrayList<Int>(detectedBlocks.size)

    try {
        for (i in detectedBlocks.indices) {
            val b = detectedBlocks[i].tightBoundingBox
            val padX = max(b.width * 0.06, 4.0 / imgW)
            val padY = max(b.height * 0.06, 4.0 / imgH)
            val left = floor((b.x - padX) * imgW).toInt().coerceIn(0, imgW - 1)
            val top = floor((b.y - padY) * imgH).toInt().coerceIn(0, imgH - 1)
            val right = ceil((b.x + b.width + padX) * imgW).toInt().coerceIn(left + 1, imgW)
            val bottom = ceil((b.y + b.height + padY) * imgH).toInt().coerceIn(top + 1, imgH)
            val w = right - left
            val h = bottom - top
            if (w < 4 || h < 4) continue
            crops.add(Bitmap.createBitmap(fullBitmap, left, top, w, h))
            validIndices.add(i)
        }

        if (crops.isEmpty()) return detectedBlocks

        // Step 3: Adaptive bucket-batched Hayai OCR v2.7 FP16 recognition.
        val predictions = hayaiBridge.recognizeCrops(crops)

        // Step 4: Merge full-accuracy Hayai text back onto each bubble's geometries.
        val predByIdx = HashMap<Int, String>(validIndices.size)
        for (k in validIndices.indices) {
            predByIdx[validIndices[k]] = predictions.getOrElse(k) { "" }
        }

        return detectedBlocks.mapIndexed { idx, block ->
            val hayaiText = predByIdx[idx]?.trim().orEmpty()
            if (hayaiText.isEmpty()) {
                block
            } else {
                applyRecognizedTextToBlock(block, hayaiText)
            }
        }
    } finally {
        for (crop in crops) {
            if (crop !== fullBitmap) crop.recycle()
        }
    }
}

/**
 * Aligns Hayai's continuous bubble transcription with the detector's `constituentBoxes`
 * so `OcrTextBlock.lines.size == lineGeometries.size` for accurate tap-to-lookup hit-testing.
 */
private fun applyRecognizedTextToBlock(block: OcrResult, recognized: String): OcrResult {
    val cleanText = recognized.replace("\r\n", "\n").trim()
    val boxes = block.constituentBoxes
    if (boxes.isNullOrEmpty() || boxes.size == 1) {
        val clearedBoxes = boxes?.map { it.copy(charSpans = null) }
        return block.copy(text = cleanText.replace("\n", ""), constituentBoxes = clearedBoxes)
    }

    val flat = cleanText.replace("\n", "")
    val isVertical = block.forcedOrientation == "vertical"
    val weights = boxes.map { box ->
        val span = if (isVertical) box.height else box.width
        span.coerceAtLeast(1e-4)
    }
    val totalWeight = weights.sum()
    val nChars = flat.length

    if (nChars <= boxes.size) {
        val trimmedBoxes = boxes.take(nChars.coerceAtLeast(1)).map { it.copy(charSpans = null) }
        val splitLines = flat.map { it.toString() }.ifEmpty { listOf("") }
        return block.copy(text = splitLines.joinToString("\n"), constituentBoxes = trimmedBoxes)
    }

    val lines = ArrayList<String>(boxes.size)
    val keptBoxes = ArrayList<BoundingBox>(boxes.size)
    var cursor = 0
    for (i in boxes.indices) {
        if (cursor >= nChars) break
        val end = if (i == boxes.lastIndex) {
            nChars
        } else {
            val share = (weights[i] / totalWeight * nChars).roundToInt().coerceAtLeast(1)
            min(cursor + share, nChars - (boxes.lastIndex - i))
        }
        if (end > cursor) {
            lines.add(flat.substring(cursor, end))
            keptBoxes.add(boxes[i].copy(charSpans = null))
            cursor = end
        }
    }
    if (cursor < nChars && lines.isNotEmpty()) {
        lines[lines.lastIndex] = lines.last() + flat.substring(cursor)
    }

    return block.copy(
        text = lines.joinToString("\n"),
        constituentBoxes = keptBoxes,
    )
}
