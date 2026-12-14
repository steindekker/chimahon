package chimahon.upscaler

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal object NativeUpscaler {
    @Volatile
    var isLoaded: Boolean = false
        private set

    init {
        try {
            System.loadLibrary("ncnn")
            System.loadLibrary("chimahon_upscaler")
            isLoaded = true
        } catch (e: UnsatisfiedLinkError) {
            Log.e("ChimahonUpscaler", "Failed to load native upscaler libraries", e)
        }
    }

    external fun nativeCreate(
        assetManager: AssetManager,
        paramAsset: String,
        binAsset: String,
        scale: Int,
        prepadding: Int,
        shrinkPad: Boolean,
        alignMultiple: Int,
        inputBlob: String,
        outputBlob: String,
    ): Long

    external fun nativeUpscaleBitmap(
        handle: Long,
        srcBitmap: Bitmap,
        dstBitmap: Bitmap,
        tileSize: Int,
        expectedGeneration: Long,
        requestId: Long,
    ): Boolean

    external fun nativeClassifyPageColor(bitmap: Bitmap): Int

    external fun nativePackQnnTile(
        srcBitmap: Bitmap,
        dstDirectBuffer: ByteBuffer,
        startX: Int,
        startY: Int,
        inDim: Int,
        format: Int,
    ): Boolean

    external fun nativeUnpackQnnTile(
        srcDirectBuffer: ByteBuffer,
        srcOrigBitmap: Bitmap?,
        dstBitmap: Bitmap,
        outDim: Int,
        cropX: Int,
        cropY: Int,
        dstX0: Int,
        dstY0: Int,
        copyW: Int,
        copyH: Int,
        format: Int,
        preserveTint: Boolean,
    ): Boolean

    external fun nativeDownscaleMitchellLinear(
        srcBitmap: Bitmap,
        dstBitmap: Bitmap,
    ): Boolean

    external fun nativeSetUiBusy(busy: Boolean)

    external fun nativeSetCancelGeneration(generation: Long)

    external fun nativeCancelRequest(requestId: Long)

    external fun nativeGetGpuProfile(): IntArray?

    external fun nativeDestroy(handle: Long)

    @Volatile
    private var cachedDiscreteDesktop: Boolean? = null

    fun isDiscreteDesktopGpu(): Boolean {
        cachedDiscreteDesktop?.let { return it }
        if (!isLoaded) return false
        val profile = runCatching { nativeGetGpuProfile() }.getOrNull()
        val discrete = profile != null && profile.size >= 4 && profile[0] == 1 && profile[3] == 1
        cachedDiscreteDesktop = discrete
        return discrete
    }
}

enum class UpscalePriority {
    PREFETCH,
    VISIBLE,
}

enum class PageColorClass {
    BW,
    TINTED,
    COLOR,
}

object MangaUpscaler {
    private const val TAG = "ChimahonUpscaler"
    private const val CACHE_DIR_NAME = "upscaled_pages"
    private const val CACHE_GEN = "v5_1_final"
    private const val MAX_CACHE_BYTES_MOBILE = 512L * 1024L * 1024L // 512 MB Hybrid WebP LRU cache
    private const val MAX_CACHE_BYTES_DESKTOP = 2L * 1024L * 1024L * 1024L // 2 GB desktop LRU cache
    private const val MAX_SPREAD_WIDTH_MOBILE = 2600 // Fold 8 unfolded dual-page spread support
    private const val MAX_SPREAD_WIDTH_DESKTOP = 5120
    private const val MAX_INPUT_WIDTH_DESKTOP = 3840
    private const val MAX_INPUT_PIXELS_MOBILE = 9_000_000L
    private const val MAX_INPUT_PIXELS_DESKTOP = 20_000_000L
    private const val DESKTOP_VULKAN_TILE_SIZE = 1024

    private fun isDesktopProfile(): Boolean {
        return HostAcceleratorClient.isAvailableForUpscale() ||
            (nativeLibraryTouched && NativeUpscaler.isDiscreteDesktopGpu()) ||
            HostAcceleratorClient.isX86Environment()
    }

    private fun maxCacheBytes(): Long {
        return if (isDesktopProfile()) MAX_CACHE_BYTES_DESKTOP else MAX_CACHE_BYTES_MOBILE
    }

    private val upscalerDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            runnable.run()
        }, "chimahon-upscaler").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    private data class ActiveRequest(
        val id: Long,
        val isPrefetch: Boolean,
        val cancelled: AtomicBoolean,
    )

    private data class UpscaleResult(
        val bitmap: Bitmap,
        val colorClass: PageColorClass,
    )

    private val diskCacheScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val nativeHandles = mutableMapOf<UpscalerModel, Long>()

    // Monotonic generation bumped on cancelAllPending()/beginSession() to abort queued & in-flight tiles.
    private val cancelGeneration = AtomicLong(0L)
    private val activeSessionId = AtomicLong(0L)
    private val nextSessionId = AtomicLong(0L)
    private val nextRequestId = AtomicLong(0L)
    private val activeRequest = AtomicReference<ActiveRequest?>(null)
    private val pendingVisibleCount = MutableStateFlow(0)

    @Volatile
    private var nativeLibraryTouched = false

    @Volatile
    private var uiBusy = false

    /**
     * Starts a new reader upscaling session, immediately cancelling any queued or mid-flight
     * work left over from a previous session.
     */
    fun beginSession(): Long {
        val sessionId = nextSessionId.incrementAndGet()
        activeSessionId.set(sessionId)
        bumpGeneration()
        return sessionId
    }

    /**
     * Cancels all queued and mid-flight upscales/prefetches by bumping the generation counter.
     * In-flight C++/Vulkan and QNN/NPU tile loops check this counter between every tile and abort
     * within ~16-50ms.
     */
    fun cancelAllPending(sessionId: Long? = null) {
        if (sessionId != null && activeSessionId.get() != sessionId) {
            return
        }
        bumpGeneration()
    }

    private fun bumpGeneration() {
        val gen = cancelGeneration.incrementAndGet()
        activeRequest.get()?.cancelled?.set(true)
        if (nativeLibraryTouched && NativeUpscaler.isLoaded) {
            NativeUpscaler.nativeSetCancelGeneration(gen)
        }
    }

    private fun preemptActivePrefetch() {
        val active = activeRequest.get() ?: return
        if (active.isPrefetch) {
            active.cancelled.set(true)
            if (nativeLibraryTouched && NativeUpscaler.isLoaded) {
                NativeUpscaler.nativeCancelRequest(active.id)
            }
        }
    }

    /**
     * Pre-warms the selected Vulkan/NPU model in the background so the first page
     * doesn't pay initialization latency.
     */
    suspend fun warmUp(context: Context, model: UpscalerModel) {
        if (model == UpscalerModel.OFF) return
        HostAcceleratorClient.init(context)
        currentCoroutineContext().ensureActive()
        val expectedGeneration = cancelGeneration.get()
        withContext(upscalerDispatcher) {
            currentCoroutineContext().ensureActive()
            if (cancelGeneration.get() != expectedGeneration) return@withContext
            if (HostAcceleratorClient.isAvailableForUpscale()) {
                // Host GPU daemon handles inference; skip loading local NCNN/QNN weights.
                return@withContext
            }
            if (!NativeUpscaler.isLoaded) return@withContext
            mutex.withLock {
                currentCoroutineContext().ensureActive()
                if (cancelGeneration.get() != expectedGeneration) return@withLock
                nativeLibraryTouched = true
                if (model.usesQnnNpu && QnnUpscaler.hasAnyQnnArtifact(context.applicationContext, model)) {
                    QnnUpscaler.ensureLoadedLocked(context.applicationContext, model)
                } else if (model.paramAsset.isNotBlank()) {
                    NativeUpscaler.nativeSetUiBusy(uiBusy)
                    NativeUpscaler.nativeSetCancelGeneration(cancelGeneration.get())
                    ensureLoadedLocked(context.applicationContext, model)
                }
            }
        }
    }

    /**
     * Signals whether the reader UI is actively scrolling/flinging so Vulkan/NPU tile
     * submission yields cleanly to SurfaceFlinger for smooth 120Hz animations.
     */
    fun setUiBusy(busy: Boolean) {
        uiBusy = busy
        QnnUpscaler.isUiBusy = busy
        if (nativeLibraryTouched && NativeUpscaler.isLoaded) {
            NativeUpscaler.nativeSetUiBusy(busy)
        }
    }

    /**
     * High-quality C++/NEON linear-light Mitchell-Netravali (B=1/3, C=1/3) downscaler for
     * crisp, moire-free Fold 8 OLED base-view fit. Returns null if native downscaling fails
     * or dimensions are invalid.
     */
    fun downscaleForDisplay(src: Bitmap, targetWidth: Int, targetHeight: Int): Bitmap? {
        if (!NativeUpscaler.isLoaded || targetWidth <= 0 || targetHeight <= 0) return null
        if (src.width == targetWidth && src.height == targetHeight) return null
        val rgbaSrc = if (src.config == Bitmap.Config.ARGB_8888) {
            src
        } else {
            runCatching { src.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull() ?: return null
        }
        val dst = runCatching {
            Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: run {
            if (rgbaSrc !== src) rgbaSrc.recycle()
            return null
        }
        val ok = NativeUpscaler.nativeDownscaleMitchellLinear(rgbaSrc, dst)
        if (rgbaSrc !== src) rgbaSrc.recycle()
        if (!ok) {
            dst.recycle()
            return null
        }
        return dst
    }

    fun getCachedUpscaledImage(
        context: Context,
        inputBytes: ByteArray? = null,
        model: UpscalerModel,
        cacheKey: String? = null,
    ): ByteArray? {
        if (model == UpscalerModel.OFF) return null
        val cacheFile = getCacheFile(context, model, inputBytes, cacheKey) ?: return null
        if (cacheFile.isFile && cacheFile.length() > 0L) {
            cacheFile.setLastModified(System.currentTimeMillis())
            return runCatching { cacheFile.readBytes() }.getOrNull()
        }
        return null
    }

    fun isCached(
        context: Context,
        model: UpscalerModel,
        cacheKey: String,
    ): Boolean {
        if (model == UpscalerModel.OFF) return false
        val cacheFile = getCacheFile(context, model, null, cacheKey) ?: return false
        return cacheFile.isFile && cacheFile.length() > 0L
    }

    /**
     * Upscales directly to a [Bitmap] for immediate zero-roundtrip display on-screen,
     * while persisting the hybrid WebP disk cache asynchronously in the background.
     */
    suspend fun upscaleToBitmap(
        context: Context,
        inputBytes: ByteArray,
        model: UpscalerModel,
        maxInputWidth: Int = 1800,
        cacheKey: String? = null,
        priority: UpscalePriority = UpscalePriority.VISIBLE,
    ): Bitmap? {
        if (model == UpscalerModel.OFF) return null
        HostAcceleratorClient.init(context)
        currentCoroutineContext().ensureActive()
        val expectedGeneration = cancelGeneration.get()

        val cacheFile = getCacheFile(context, model, inputBytes, cacheKey)
        if (cacheFile != null && cacheFile.isFile && cacheFile.length() > 0L) {
            cacheFile.setLastModified(System.currentTimeMillis())
            return withContext(Dispatchers.IO) {
                currentCoroutineContext().ensureActive()
                runCatching { BitmapFactory.decodeFile(cacheFile.absolutePath) }.getOrNull()
            }
        }

        if (priority == UpscalePriority.PREFETCH && pendingVisibleCount.value > 0) {
            pendingVisibleCount.first { it == 0 }
            currentCoroutineContext().ensureActive()
            if (cancelGeneration.get() != expectedGeneration) return null
        }

        val isVisible = priority == UpscalePriority.VISIBLE
        if (isVisible) {
            pendingVisibleCount.update { it + 1 }
            preemptActivePrefetch()
        }

        return try {
            withContext(upscalerDispatcher) {
                currentCoroutineContext().ensureActive()
                if (cancelGeneration.get() != expectedGeneration) return@withContext null
                if (!isVisible && pendingVisibleCount.value > 0) return@withContext null

                if (cacheFile != null && cacheFile.isFile && cacheFile.length() > 0L) {
                    cacheFile.setLastModified(System.currentTimeMillis())
                    return@withContext runCatching { BitmapFactory.decodeFile(cacheFile.absolutePath) }.getOrNull()
                }

                val result = runUpscaleNative(
                    context = context,
                    inputBytes = inputBytes,
                    model = model,
                    maxInputWidth = maxInputWidth,
                    expectedGeneration = expectedGeneration,
                    priority = priority,
                ) ?: return@withContext null

                val dstBitmap = result.bitmap
                if (!currentCoroutineContext().isActive || cancelGeneration.get() != expectedGeneration) {
                    dstBitmap.recycle()
                    return@withContext null
                }

                if (cacheFile != null) {
                    val copyForDisk = runCatching { dstBitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                    if (copyForDisk != null) {
                        val colorClass = result.colorClass
                        diskCacheScope.launch {
                            try {
                                val encoded = encodeHybridWebp(copyForDisk, colorClass)
                                cacheFile.parentFile?.mkdirs()
                                val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
                                tmp.writeBytes(encoded)
                                tmp.renameTo(cacheFile)
                                trimCacheIfNeeded(cacheFile.parentFile!!)
                            } catch (_: Throwable) {
                                // Best-effort disk cache
                            } finally {
                                copyForDisk.recycle()
                            }
                        }
                    }
                }

                dstBitmap
            }
        } finally {
            if (isVisible) {
                pendingVisibleCount.update { (it - 1).coerceAtLeast(0) }
            }
        }
    }

    /**
     * Upscales encoded image bytes if [model] is enabled and returns hybrid WebP bytes
     * (WEBP_LOSSLESS for B&W/Tinted, WEBP_LOSSY Q95 for Color/Webtoon).
     */
    suspend fun upscaleEncodedImage(
        context: Context,
        inputBytes: ByteArray,
        model: UpscalerModel,
        maxInputWidth: Int = 1800,
        cacheKey: String? = null,
        priority: UpscalePriority = UpscalePriority.VISIBLE,
    ): ByteArray? {
        if (model == UpscalerModel.OFF) return null
        HostAcceleratorClient.init(context)
        currentCoroutineContext().ensureActive()
        val expectedGeneration = cancelGeneration.get()

        val cacheFile = getCacheFile(context, model, inputBytes, cacheKey)
        if (cacheFile != null && cacheFile.isFile && cacheFile.length() > 0L) {
            cacheFile.setLastModified(System.currentTimeMillis())
            return runCatching { cacheFile.readBytes() }.getOrNull()
        }

        if (priority == UpscalePriority.PREFETCH && pendingVisibleCount.value > 0) {
            pendingVisibleCount.first { it == 0 }
            currentCoroutineContext().ensureActive()
            if (cancelGeneration.get() != expectedGeneration) return null
        }

        val isVisible = priority == UpscalePriority.VISIBLE
        if (isVisible) {
            pendingVisibleCount.update { it + 1 }
            preemptActivePrefetch()
        }

        return try {
            withContext(upscalerDispatcher) {
                currentCoroutineContext().ensureActive()
                if (cancelGeneration.get() != expectedGeneration) return@withContext null
                if (!isVisible && pendingVisibleCount.value > 0) return@withContext null

                if (cacheFile != null && cacheFile.isFile && cacheFile.length() > 0L) {
                    cacheFile.setLastModified(System.currentTimeMillis())
                    return@withContext runCatching { cacheFile.readBytes() }.getOrNull()
                }

                // Fast host GPU path: host upscales AND encodes hybrid WebP directly via native libwebp.
                if (HostAcceleratorClient.isAvailableForUpscale() &&
                    fitsInputLimits(inputBytes, maxInputWidth, desktop = true)
                ) {
                    val hostWebp = HostAcceleratorClient.upscaleToWebp(inputBytes, model.name)
                    if (hostWebp != null) {
                        if (!currentCoroutineContext().isActive ||
                            cancelGeneration.get() != expectedGeneration ||
                            (!isVisible && pendingVisibleCount.value > 0)
                        ) {
                            return@withContext null
                        }
                        if (cacheFile != null && cancelGeneration.get() == expectedGeneration) {
                            runCatching {
                                cacheFile.parentFile?.mkdirs()
                                val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
                                tmp.writeBytes(hostWebp)
                                tmp.renameTo(cacheFile)
                                trimCacheIfNeeded(cacheFile.parentFile!!)
                            }
                        }
                        return@withContext hostWebp
                    }
                    if (shouldSkipLocalFallbackForHostBwOnly(
                            requestedModel = model,
                            hostAvailableForUpscale = HostAcceleratorClient.isAvailableForUpscale(),
                            hostSupportsColorFallback = HostAcceleratorClient.supportsUpscalerModel(
                                UpscalerModel.REALESRGAN_ANIME_2X.name,
                            ),
                        )
                    ) {
                        Log.d(
                            TAG,
                            "Host GPU advertises ${model.name} without color fallback; leaving color page untouched",
                        )
                        return@withContext null
                    }
                }

                val result = runUpscaleNative(
                    context = context,
                    inputBytes = inputBytes,
                    model = model,
                    maxInputWidth = maxInputWidth,
                    expectedGeneration = expectedGeneration,
                    priority = priority,
                ) ?: return@withContext null

                val dstBitmap = result.bitmap
                if (!currentCoroutineContext().isActive ||
                    cancelGeneration.get() != expectedGeneration ||
                    (!isVisible && pendingVisibleCount.value > 0)
                ) {
                    dstBitmap.recycle()
                    return@withContext null
                }

                val encoded = try {
                    encodeHybridWebp(dstBitmap, result.colorClass)
                } finally {
                    dstBitmap.recycle()
                }

                if (cacheFile != null && cancelGeneration.get() == expectedGeneration) {
                    runCatching {
                        cacheFile.parentFile?.mkdirs()
                        val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
                        tmp.writeBytes(encoded)
                        tmp.renameTo(cacheFile)
                        trimCacheIfNeeded(cacheFile.parentFile!!)
                    }
                }

                encoded
            }
        } finally {
            if (isVisible) {
                pendingVisibleCount.update { (it - 1).coerceAtLeast(0) }
            }
        }
    }

    /**
     * Encodes an upscaled bitmap using hybrid WebP:
     * - B&W / Tinted manga: WEBP_LOSSLESS (zero DCT ringing on kanji & screentones)
     * - Color / Webtoon: WEBP_LOSSY Q95 (smooth gradients, compact, zero 4:2:0 JPEG blocking)
     */
    fun encodeHybridWebp(bitmap: Bitmap, colorClass: PageColorClass): ByteArray {
        return ByteArrayOutputStream().use { out ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (colorClass == PageColorClass.COLOR) {
                    bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 95, out)
                } else {
                    // For WEBP_LOSSLESS on Android 11+, quality controls encoding speed vs effort (still 100% lossless)
                    bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSLESS, 50, out)
                }
            } else {
                @Suppress("DEPRECATION")
                bitmap.compress(Bitmap.CompressFormat.WEBP, if (colorClass == PageColorClass.COLOR) 95 else 100, out)
            }
            out.toByteArray()
        }
    }

    private suspend fun runUpscaleNative(
        context: Context,
        inputBytes: ByteArray,
        model: UpscalerModel,
        maxInputWidth: Int,
        expectedGeneration: Long,
        priority: UpscalePriority,
    ): UpscaleResult? {
        val ctx = currentCoroutineContext()
        ctx.ensureActive()
        val isPrefetch = priority == UpscalePriority.PREFETCH
        val requestCancelled = AtomicBoolean(false)

        fun isAborted(): Boolean {
            return requestCancelled.get() ||
                cancelGeneration.get() != expectedGeneration ||
                !ctx.isActive ||
                (isPrefetch && pendingVisibleCount.value > 0)
        }

        if (isAborted()) return null

        val useHost = HostAcceleratorClient.isAvailableForUpscale()
        val desktop = useHost || NativeUpscaler.isDiscreteDesktopGpu() || HostAcceleratorClient.isX86Environment()

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(inputBytes, 0, inputBytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null

        // Allow Fold 8 unfolded dual-page spreads (and 4K/5K spreads on desktop GPUs)
        val baseMaxWidth = if (desktop) maxOf(maxInputWidth, MAX_INPUT_WIDTH_DESKTOP) else maxInputWidth
        val spreadCap = if (desktop) MAX_SPREAD_WIDTH_DESKTOP else MAX_SPREAD_WIDTH_MOBILE
        val pixelCap = if (desktop) MAX_INPUT_PIXELS_DESKTOP else MAX_INPUT_PIXELS_MOBILE
        val effectiveMaxWidth = if (width > height) maxOf(baseMaxWidth, spreadCap) else baseMaxWidth
        if (width > effectiveMaxWidth) {
            return null
        }
        if (width.toLong() * height.toLong() > pixelCap) {
            return null
        }

        if (useHost) {
            val hostStartNs = System.nanoTime()
            val hostResult = HostAcceleratorClient.upscaleToBitmap(inputBytes, model.name)
            if (hostResult != null) {
                if (isAborted()) {
                    hostResult.bitmap.recycle()
                    return null
                }
                val elapsedMs = (System.nanoTime() - hostStartNs) / 1_000_000L
                Log.d(
                    TAG,
                    "Host GPU upscaled ${width}x${height} -> ${hostResult.bitmap.width}x${hostResult.bitmap.height} " +
                        "with ${hostResult.effectiveModel} (requested=${model.name}, ${hostResult.colorClass}) in ${elapsedMs}ms",
                )
                return UpscaleResult(hostResult.bitmap, hostResult.colorClass)
            }
            if (shouldSkipLocalFallbackForHostBwOnly(
                    requestedModel = model,
                    hostAvailableForUpscale = HostAcceleratorClient.isAvailableForUpscale(),
                    hostSupportsColorFallback = HostAcceleratorClient.supportsUpscalerModel(
                        UpscalerModel.REALESRGAN_ANIME_2X.name,
                    ),
                )
            ) {
                Log.d(
                    TAG,
                    "Host GPU advertises ${model.name} without color fallback; leaving color page untouched",
                )
                return null
            }
        }

        ctx.ensureActive()
        if (isAborted()) return null

        val decodeOpts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(inputBytes, 0, inputBytes.size, decodeOpts)
            ?: return null
        val srcBitmap = if (decoded.config == Bitmap.Config.ARGB_8888) {
            decoded
        } else {
            decoded.copy(Bitmap.Config.ARGB_8888, false).also { decoded.recycle() }
        }

        if (isAborted()) {
            srcBitmap.recycle()
            return null
        }

        val dstBitmap = try {
            Bitmap.createBitmap(
                srcBitmap.width * model.scale,
                srcBitmap.height * model.scale,
                Bitmap.Config.ARGB_8888,
            )
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "OOM allocating upscaled bitmap (${srcBitmap.width}x${srcBitmap.height})", e)
            srcBitmap.recycle()
            return null
        }

        val startNs = System.nanoTime()
        val colorClass = classifyPageColor(srcBitmap)
        if (shouldSkipLocalFallbackForHostBwOnly(
                requestedModel = model,
                hostAvailableForUpscale = HostAcceleratorClient.isAvailableForUpscale(),
                hostSupportsColorFallback = HostAcceleratorClient.supportsUpscalerModel(
                    UpscalerModel.REALESRGAN_ANIME_2X.name,
                ),
                colorClass = colorClass,
            )
        ) {
            Log.d(
                TAG,
                "Color page with ${model.name} on desktop host without color model; leaving original untouched",
            )
            srcBitmap.recycle()
            dstBitmap.recycle()
            return null
        }
        val effectiveModel = when {
            model.bwOnly && colorClass == PageColorClass.COLOR -> {
                Log.d(TAG, "Color/webtoon page detected; routing ${model.name} -> REALESRGAN_ANIME_2X")
                UpscalerModel.REALESRGAN_ANIME_2X
            }
            model.usesQnnNpu &&
                model.paramAsset.isBlank() &&
                !QnnUpscaler.hasAnyQnnArtifact(context.applicationContext, model) -> {
                // Graceful fallback if a QNN-only model hasn't been synced yet
                val fallback = if (colorClass == PageColorClass.COLOR) {
                    UpscalerModel.REALESRGAN_ANIME_2X
                } else {
                    UpscalerModel.MANGAJANAI_SPAN96_2X
                }
                Log.w(TAG, "QNN artifact missing for ${model.name}; falling back to ${fallback.name}")
                fallback
            }
            else -> model
        }
        val runOnQnn = effectiveModel.usesQnnNpu && QnnUpscaler.hasAnyQnnArtifact(context.applicationContext, effectiveModel)

        val completionHandle = ctx[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                requestCancelled.set(true)
                val active = activeRequest.get()
                if (active != null && active.cancelled === requestCancelled) {
                    if (nativeLibraryTouched && NativeUpscaler.isLoaded) {
                        NativeUpscaler.nativeCancelRequest(active.id)
                    }
                }
            }
        }

        val success = try {
            ctx.ensureActive()
            if (isAborted()) {
                false
            } else {
                mutex.withLock {
                    ctx.ensureActive()
                    if (isAborted()) {
                        false
                    } else {
                        val requestId = nextRequestId.incrementAndGet()
                        val req = ActiveRequest(
                            id = requestId,
                            isPrefetch = isPrefetch,
                            cancelled = requestCancelled,
                        )
                        activeRequest.set(req)
                        try {
                            if (isAborted()) {
                                false
                            } else if (runOnQnn) {
                                QnnUpscaler.upscaleBitmapLocked(
                                    appContext = context.applicationContext,
                                    model = effectiveModel,
                                    srcBitmap = srcBitmap,
                                    dstBitmap = dstBitmap,
                                    preserveTint = colorClass == PageColorClass.TINTED,
                                    isCancelled = ::isAborted,
                                )
                            } else if (!NativeUpscaler.isLoaded) {
                                false
                            } else {
                                nativeLibraryTouched = true
                                NativeUpscaler.nativeSetUiBusy(uiBusy)
                                NativeUpscaler.nativeSetCancelGeneration(cancelGeneration.get())
                                if (isAborted()) {
                                    false
                                } else {
                                    val handle = ensureLoadedLocked(context.applicationContext, effectiveModel)
                                    if (handle == 0L || isAborted()) {
                                        false
                                    } else {
                                        val effectiveTileSize = if (NativeUpscaler.isDiscreteDesktopGpu()) {
                                            maxOf(effectiveModel.tileSize, DESKTOP_VULKAN_TILE_SIZE)
                                        } else {
                                            effectiveModel.tileSize
                                        }
                                        NativeUpscaler.nativeUpscaleBitmap(
                                            handle = handle,
                                            srcBitmap = srcBitmap,
                                            dstBitmap = dstBitmap,
                                            tileSize = effectiveTileSize,
                                            expectedGeneration = expectedGeneration,
                                            requestId = requestId,
                                        )
                                    }
                                }
                            }
                        } finally {
                            activeRequest.compareAndSet(req, null)
                        }
                    }
                }
            }
        } finally {
            completionHandle?.dispose()
            srcBitmap.recycle()
        }

        if (!success) {
            dstBitmap.recycle()
            return null
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        Log.d(
            TAG,
            "Upscaled ${width}x${height} -> ${dstBitmap.width}x${dstBitmap.height} " +
                "with ${effectiveModel.name} ($colorClass) in ${elapsedMs}ms",
        )
        return UpscaleResult(dstBitmap, colorClass)
    }

    fun classifyPageColor(bitmap: Bitmap): PageColorClass {
        if (NativeUpscaler.isLoaded && bitmap.config == Bitmap.Config.ARGB_8888) {
            return when (NativeUpscaler.nativeClassifyPageColor(bitmap)) {
                2 -> PageColorClass.COLOR
                1 -> PageColorClass.TINTED
                else -> PageColorClass.BW
            }
        }
        // Fallback path if native library isn't loaded
        val w = bitmap.width
        val h = bitmap.height
        val stepX = maxOf(1, w / 64)
        val stepY = maxOf(1, h / 64)
        var sampled = 0
        var colorful = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val px = bitmap.getPixel(x, y)
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val spread = maxOf(r, g, b) - minOf(r, g, b)
                if (spread > 18) colorful++
                sampled++
                x += stepX
            }
            y += stepY
        }
        return if (sampled > 0 && colorful * 50 > sampled) PageColorClass.COLOR else PageColorClass.BW
    }

    suspend fun release() {
        cancelAllPending()
        mutex.withLock {
            QnnUpscaler.releaseLocked()
            nativeHandles.values.forEach { handle ->
                if (handle != 0L) {
                    NativeUpscaler.nativeDestroy(handle)
                }
            }
            nativeHandles.clear()
        }
    }

    private fun ensureLoadedLocked(appContext: Context, model: UpscalerModel): Long {
        nativeHandles[model]?.let { existing ->
            if (existing != 0L) return existing
        }
        val loadStartNs = System.nanoTime()
        val handle = NativeUpscaler.nativeCreate(
            assetManager = appContext.assets,
            paramAsset = model.paramAsset,
            binAsset = model.binAsset,
            scale = model.scale,
            prepadding = model.prepadding,
            shrinkPad = model.shrinkPad,
            alignMultiple = model.alignMultiple,
            inputBlob = model.inputBlob,
            outputBlob = model.outputBlob,
        )
        val loadMs = (System.nanoTime() - loadStartNs) / 1_000_000L
        Log.i(TAG, "ensureLoadedLocked(${model.name}) took ${loadMs}ms (handle=$handle)")
        if (handle != 0L) {
            nativeHandles[model] = handle
        }
        return handle
    }

    private fun getCacheFile(
        context: Context,
        model: UpscalerModel,
        inputBytes: ByteArray?,
        cacheKey: String?,
    ): File? {
        val keyPart = if (!cacheKey.isNullOrBlank()) {
            cacheKey.replace(Regex("[^A-Za-z0-9._-]"), "_")
        } else if (inputBytes != null) {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(inputBytes)
            digest.digest().joinToString("") { "%02x".format(it) }.take(32)
        } else {
            return null
        }
        return File(File(context.cacheDir, CACHE_DIR_NAME), "${model.name.lowercase()}_${CACHE_GEN}_$keyPart.webp")
    }

    private fun fitsInputLimits(inputBytes: ByteArray, maxInputWidth: Int, desktop: Boolean): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(inputBytes, 0, inputBytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return false
        val baseMaxWidth = if (desktop) maxOf(maxInputWidth, MAX_INPUT_WIDTH_DESKTOP) else maxInputWidth
        val spreadCap = if (desktop) MAX_SPREAD_WIDTH_DESKTOP else MAX_SPREAD_WIDTH_MOBILE
        val pixelCap = if (desktop) MAX_INPUT_PIXELS_DESKTOP else MAX_INPUT_PIXELS_MOBILE
        val effectiveMaxWidth = if (width > height) maxOf(baseMaxWidth, spreadCap) else baseMaxWidth
        return width <= effectiveMaxWidth && width.toLong() * height.toLong() <= pixelCap
    }

    /**
     * When running against a desktop host GPU daemon that only advertises a B&W model (e.g.
     * [UpscalerModel.HOSHI_RESUNET_2X] without [UpscalerModel.REALESRGAN_ANIME_2X]), leave COLOR
     * pages untouched instead of falling back to slow local NCNN inside the container.
     * Always returns `false` on mobile devices where [hostAvailableForUpscale] is `false`.
     */
    internal fun shouldSkipLocalFallbackForHostBwOnly(
        requestedModel: UpscalerModel,
        hostAvailableForUpscale: Boolean,
        hostSupportsColorFallback: Boolean,
        colorClass: PageColorClass? = null,
    ): Boolean {
        if (!hostAvailableForUpscale || !requestedModel.bwOnly || hostSupportsColorFallback) {
            return false
        }
        return colorClass == null || colorClass == PageColorClass.COLOR
    }

    private fun trimCacheIfNeeded(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        val maxBytes = maxCacheBytes()
        // Clean up legacy .jpg and pre-v2 cache entries from older model weights
        var total = 0L
        val active = mutableListOf<File>()
        for (file in files) {
            if (file.name.endsWith(".jpg") || !file.name.contains("_${CACHE_GEN}_")) {
                file.delete()
            } else {
                total += file.length()
                active.add(file)
            }
        }
        if (total <= maxBytes) return
        val sorted = active.sortedBy { it.lastModified() }
        for (file in sorted) {
            if (total <= maxBytes * 3 / 4) break
            val len = file.length()
            if (file.delete()) {
                total -= len
            }
        }
    }
}
