package chimahon.upscaler

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors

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
    ): Boolean

    external fun nativeSetUiBusy(busy: Boolean)

    external fun nativeDestroy(handle: Long)
}

object MangaUpscaler {
    private const val TAG = "ChimahonUpscaler"
    private const val CACHE_DIR_NAME = "upscaled_pages"
    private const val MAX_CACHE_BYTES = 160L * 1024L * 1024L // 160 MB LRU cache

    private val upscalerDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            runnable.run()
        }, "chimahon-upscaler").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    private val diskCacheScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val nativeHandles = mutableMapOf<UpscalerModel, Long>()

    /**
     * Pre-warms the selected Vulkan model in the background so the first page
     * doesn't pay shader compilation latency.
     */
    suspend fun warmUp(context: Context, model: UpscalerModel) {
        if (model == UpscalerModel.OFF || !NativeUpscaler.isLoaded) return
        withContext(upscalerDispatcher) {
            mutex.withLock {
                ensureLoadedLocked(context.applicationContext, model)
            }
        }
    }

    /**
     * Signals whether the reader UI is actively scrolling/flinging so Vulkan tile
     * submission yields cleanly to SurfaceFlinger for smooth 120Hz animations.
     */
    fun setUiBusy(busy: Boolean) {
        if (NativeUpscaler.isLoaded) {
            NativeUpscaler.nativeSetUiBusy(busy)
        }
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
     * while persisting the JPEG disk cache asynchronously in the background.
     */
    suspend fun upscaleToBitmap(
        context: Context,
        inputBytes: ByteArray,
        model: UpscalerModel,
        maxInputWidth: Int = 1600,
        cacheKey: String? = null,
    ): Bitmap? {
        if (model == UpscalerModel.OFF || !NativeUpscaler.isLoaded) return null

        val cacheFile = getCacheFile(context, model, inputBytes, cacheKey)
        if (cacheFile != null && cacheFile.isFile && cacheFile.length() > 0L) {
            cacheFile.setLastModified(System.currentTimeMillis())
            return withContext(Dispatchers.IO) {
                runCatching { BitmapFactory.decodeFile(cacheFile.absolutePath) }.getOrNull()
            }
        }

        return withContext(upscalerDispatcher) {
            if (cacheFile != null && cacheFile.isFile && cacheFile.length() > 0L) {
                cacheFile.setLastModified(System.currentTimeMillis())
                return@withContext runCatching { BitmapFactory.decodeFile(cacheFile.absolutePath) }.getOrNull()
            }

            val dstBitmap = runUpscaleNative(context, inputBytes, model, maxInputWidth) ?: return@withContext null

            if (cacheFile != null) {
                val copyForDisk = runCatching { dstBitmap.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                if (copyForDisk != null) {
                    diskCacheScope.launch {
                        try {
                            val encoded = ByteArrayOutputStream().use { out ->
                                copyForDisk.compress(Bitmap.CompressFormat.JPEG, 92, out)
                                out.toByteArray()
                            }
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
    }

    /**
     * Upscales encoded image bytes if [model] is enabled and the image's width is at most
     * [maxInputWidth] (skipping already-HD scans). Returns the upscaled JPEG bytes,
     * or null if upscaling was skipped or failed.
     */
    suspend fun upscaleEncodedImage(
        context: Context,
        inputBytes: ByteArray,
        model: UpscalerModel,
        maxInputWidth: Int = 1600,
        cacheKey: String? = null,
    ): ByteArray? {
        if (model == UpscalerModel.OFF || !NativeUpscaler.isLoaded) return null

        val cacheFile = getCacheFile(context, model, inputBytes, cacheKey)
        if (cacheFile != null && cacheFile.isFile && cacheFile.length() > 0L) {
            cacheFile.setLastModified(System.currentTimeMillis())
            return runCatching { cacheFile.readBytes() }.getOrNull()
        }

        return withContext(upscalerDispatcher) {
            if (cacheFile != null && cacheFile.isFile && cacheFile.length() > 0L) {
                cacheFile.setLastModified(System.currentTimeMillis())
                return@withContext runCatching { cacheFile.readBytes() }.getOrNull()
            }

            val dstBitmap = runUpscaleNative(context, inputBytes, model, maxInputWidth) ?: return@withContext null

            val encoded = try {
                ByteArrayOutputStream().use { out ->
                    dstBitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    out.toByteArray()
                }
            } finally {
                dstBitmap.recycle()
            }

            if (cacheFile != null) {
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
    }

    private suspend fun runUpscaleNative(
        context: Context,
        inputBytes: ByteArray,
        model: UpscalerModel,
        maxInputWidth: Int,
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(inputBytes, 0, inputBytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0 || width > maxInputWidth) {
            return null
        }
        if (width.toLong() * height.toLong() > 6_000_000L) {
            return null
        }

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
        val success = try {
            mutex.withLock {
                val handle = ensureLoadedLocked(context.applicationContext, model)
                if (handle == 0L) {
                    false
                } else {
                    NativeUpscaler.nativeUpscaleBitmap(handle, srcBitmap, dstBitmap, model.tileSize)
                }
            }
        } finally {
            srcBitmap.recycle()
        }

        if (!success) {
            dstBitmap.recycle()
            return null
        }

        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        Log.d(TAG, "Upscaled ${width}x${height} -> ${dstBitmap.width}x${dstBitmap.height} with ${model.name} in ${elapsedMs}ms")
        return dstBitmap
    }

    suspend fun release() {
        mutex.withLock {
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
        return File(File(context.cacheDir, CACHE_DIR_NAME), "${model.name.lowercase()}_$keyPart.jpg")
    }

    private fun trimCacheIfNeeded(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_CACHE_BYTES) return
        val sorted = files.sortedBy { it.lastModified() }
        for (file in sorted) {
            if (total <= MAX_CACHE_BYTES * 3 / 4) break
            val len = file.length()
            if (file.delete()) {
                total -= len
            }
        }
    }
}
