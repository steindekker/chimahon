package chimahon.upscaler

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.system.Os
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections

/**
 * Runs static-tile manga upscalers on Qualcomm Hexagon v81 NPU (HTP) via ONNX Runtime QNN EP.
 *
 * Key optimizations over the initial v1 prototype:
 * - Static 384x384 tiles (TILE=352, PAD=16): halves tile count (24 -> 12 on 960x1378).
 * - Shifted edge tiles: avoids wasted edge-replicated padding on right/bottom boundaries.
 * - Direct C++/NEON bitmap <-> DirectByteBuffer packing/unpacking (zero Kotlin pixel loops).
 * - Supports uint8 NHWC RGB [1,H,W,3], uint8 NHWC Y [1,H,W,1] (1-ch luminance with sepia tint
 *   preservation), and float32 NCHW [1,3,H,W] models automatically from ONNX TensorInfo.
 * - Uses htp_graph_finalization_optimization_mode=3 and loads pre-compiled AOT v81 context
 *   binaries directly (allowing libQnnHtpPrepare.so to be stripped for production builds).
 */
internal object QnnUpscaler {
    private const val TAG = "ChimahonQnnUpscaler"
    private const val SCALE = 2
    private const val PAD = 16

    // Native pack/unpack format IDs matching chimahon_upscaler.cpp
    private const val FMT_U8_NHWC_RGB = 0
    private const val FMT_F32_NCHW_RGB = 1
    private const val FMT_U8_NHWC_Y = 2

    @Volatile
    var isUiBusy: Boolean = false

    private data class LoadedSession(
        val model: UpscalerModel,
        val session: OrtSession,
        val inputName: String,
        val inputShape: LongArray,
        val inDim: Int,
        val outDim: Int,
        val tileSize: Int,
        val format: Int,
        val inputBuffer: ByteBuffer,
        val outputBuffer: ByteBuffer,
    )

    private const val MAX_CACHED_SESSIONS = 2

    private var env: OrtEnvironment? = null
    private val sessions = LinkedHashMap<UpscalerModel, LoadedSession>(4, 0.75f, true)

    private fun searchDirs(context: Context): List<File> {
        val dirs = mutableListOf(File(context.filesDir, "upscaler"))
        context.getExternalFilesDir("upscaler")?.let { dirs.add(it) }
        return dirs
    }

    private fun findContextFile(context: Context, model: UpscalerModel): File? {
        if (model.qnnContextFilename.isBlank()) return null
        for (dir in searchDirs(context)) {
            val primary = File(dir, model.qnnContextFilename)
            if (primary.isFile && primary.length() > 0L) return primary
        }
        // Only fall back to legacy 288 context if no 384 ONNX model is available to compile
        if (model == UpscalerModel.MANGAJANAI_1200P_2X) {
            val has384Model = findModelFile(context, model)?.name?.contains("384") == true
            if (!has384Model) {
                for (dir in searchDirs(context)) {
                    val legacy = File(dir, "mangajanai_1200p_2x_v81_ctx.onnx")
                    if (legacy.isFile && legacy.length() > 0L) return legacy
                }
            }
        }
        return null
    }

    fun findModelFile(context: Context, model: UpscalerModel): File? {
        for (candidate in model.qnnModelCandidates) {
            for (dir in searchDirs(context)) {
                val f = File(dir, candidate)
                if (f.isFile && f.length() > 0L) return f
            }
        }
        return null
    }

    fun hasAnyQnnArtifact(context: Context, model: UpscalerModel): Boolean {
        return findContextFile(context, model) != null || findModelFile(context, model) != null
    }

    fun ensureLoadedLocked(appContext: Context, model: UpscalerModel): Boolean {
        if (sessions.containsKey(model)) {
            sessions[model] // touch LRU
            return true
        }
        while (sessions.size >= MAX_CACHED_SESSIONS) {
            val eldest = sessions.entries.firstOrNull() ?: break
            runCatching { eldest.value.session.close() }
            sessions.remove(eldest.key)
            Log.i(TAG, "Evicted LRU QNN HTP session: ${eldest.key.name}")
        }

        val nativeLibDir = appContext.applicationInfo.nativeLibraryDir
        val htpLib = File(nativeLibDir, "libQnnHtp.so")
        if (!htpLib.isFile) {
            Log.e(TAG, "libQnnHtp.so not found in $nativeLibDir")
            return false
        }

        val ctxDir = File(appContext.filesDir, "upscaler").apply { mkdirs() }
        val existingCtx = findContextFile(appContext, model)
        val modelFile = findModelFile(appContext, model)
        val hasCachedCtx = existingCtx != null

        if (!hasCachedCtx && modelFile == null) {
            Log.w(
                TAG,
                "QNN artifact not found for ${model.name}. Expected ${model.qnnContextFilename} or " +
                    "${model.qnnModelCandidates.firstOrNull()} in ${appContext.getExternalFilesDir("upscaler")?.absolutePath}",
            )
            return false
        }

        val targetCtxFile = existingCtx ?: File(
            ctxDir,
            if (modelFile != null && modelFile.name.contains("288")) {
                "mangajanai_1200p_2x_v81_ctx.onnx"
            } else {
                model.qnnContextFilename
            },
        )

        try {
            val adspPath = "$nativeLibDir;/system/lib/rfsa/adsp;/system/vendor/lib/rfsa/adsp;/dsp"
            Os.setenv("ADSP_LIBRARY_PATH", adspPath, true)
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to set ADSP_LIBRARY_PATH", e)
        }

        return try {
            val ortEnv = env ?: OrtEnvironment.getEnvironment().also { env = it }
            val startNs = System.nanoTime()

            val opts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                val qnnOptions = mutableMapOf(
                    "backend_path" to htpLib.absolutePath,
                    "htp_performance_mode" to "burst",
                    "enable_htp_fp16_precision" to "1",
                    "htp_graph_finalization_optimization_mode" to "3",
                )
                if (!hasCachedCtx) {
                    addConfigEntry("ep.context_enable", "1")
                    addConfigEntry("ep.context_file_path", targetCtxFile.absolutePath)
                    addConfigEntry("ep.context_embed_mode", "0")
                }
                addQnn(qnnOptions)
            }

            val pathToLoad = if (hasCachedCtx) {
                Log.i(TAG, "Loading AOT/cached QNN HTP context: ${targetCtxFile.absolutePath}")
                targetCtxFile.absolutePath
            } else {
                Log.i(TAG, "Compiling ${modelFile!!.name} for QNN HTP (opt_mode=3, caching to ${targetCtxFile.name})...")
                modelFile.absolutePath
            }

            val created = ortEnv.createSession(pathToLoad, opts)
            val inputName = created.inputNames.firstOrNull() ?: "input"
            val tInfo = created.inputInfo[inputName]?.info as? TensorInfo
            val shape = tInfo?.shape ?: longArrayOf(1L, 3L, 384L, 384L)
            val javaType = tInfo?.type ?: OnnxJavaType.FLOAT

            val format: Int
            val inDim: Int
            val inputBytes: Int
            if (javaType == OnnxJavaType.UINT8) {
                // NHWC: [1, H, W, C]
                inDim = shape[1].toInt().coerceAtLeast(64)
                val channels = shape[3].toInt()
                format = if (channels == 1) FMT_U8_NHWC_Y else FMT_U8_NHWC_RGB
                inputBytes = inDim * inDim * channels
            } else {
                // NCHW: [1, 3, H, W]
                inDim = shape[2].toInt().coerceAtLeast(64)
                format = FMT_F32_NCHW_RGB
                inputBytes = 3 * inDim * inDim * 4
            }

            val outDim = inDim * SCALE
            val tileSize = (inDim - PAD * 2).coerceAtLeast(64)
            val directBuf = ByteBuffer.allocateDirect(inputBytes).order(ByteOrder.nativeOrder())
            val outBytes = when (format) {
                FMT_U8_NHWC_Y -> outDim * outDim
                FMT_U8_NHWC_RGB -> outDim * outDim * 3
                else -> 3 * outDim * outDim * 4
            }
            val directOutBuf = ByteBuffer.allocateDirect(outBytes).order(ByteOrder.nativeOrder())

            sessions[model] = LoadedSession(
                model = model,
                session = created,
                inputName = inputName,
                inputShape = shape,
                inDim = inDim,
                outDim = outDim,
                tileSize = tileSize,
                format = format,
                inputBuffer = directBuf,
                outputBuffer = directOutBuf,
            )

            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            Log.i(
                TAG,
                "QNN HTP session ready in ${elapsedMs}ms (model=${model.name}, cached=$hasCachedCtx, " +
                    "inDim=$inDim, tile=$tileSize, fmt=$format, shape=${shape.contentToString()})",
            )
            true
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to initialize QNN HTP session for ${model.name}", e)
            if (!hasCachedCtx && targetCtxFile.exists()) {
                targetCtxFile.delete()
            }
            false
        }
    }

    fun upscaleBitmapLocked(
        appContext: Context,
        model: UpscalerModel,
        srcBitmap: Bitmap,
        dstBitmap: Bitmap,
        preserveTint: Boolean = false,
        isCancelled: () -> Boolean = { false },
    ): Boolean {
        if (isCancelled()) return false
        if (!NativeUpscaler.isLoaded) {
            Log.e(TAG, "Native library not loaded for NEON QNN packing")
            return false
        }
        if (!ensureLoadedLocked(appContext, model)) return false
        if (isCancelled()) return false
        val ortEnv = env ?: return false
        val sess = sessions[model] ?: return false

        val srcW = srcBitmap.width
        val srcH = srcBitmap.height
        val dstW = dstBitmap.width
        val dstH = dstBitmap.height
        if (dstW != srcW * SCALE || dstH != srcH * SCALE) return false

        val tile = sess.tileSize
        val inDim = sess.inDim
        val outDim = sess.outDim
        val format = sess.format

        // Build shifted tile origins so edge tiles avoid wasted border padding when image >= tileSize
        val xStarts = buildShiftedTileStarts(srcW, tile)
        val yStarts = buildShiftedTileStarts(srcH, tile)
        val totalTiles = xStarts.size * yStarts.size

        val startNs = System.nanoTime()
        var packNs = 0L
        var inferNs = 0L
        var unpackNs = 0L

        for (ty in yStarts.indices) {
            if (isCancelled()) {
                Log.i(TAG, "QNN HTP upscale aborted mid-page before tile row $ty/${yStarts.size}")
                return false
            }
            val y0 = yStarts[ty]
            val copyH = minOf(tile, srcH - y0) * SCALE

            for (tx in xStarts.indices) {
                if (isCancelled()) {
                    Log.i(TAG, "QNN HTP upscale aborted mid-page at tile ($tx,$ty)")
                    return false
                }
                var waits = 0
                while (isUiBusy && waits < 600) {
                    if (isCancelled()) return false
                    try {
                        Thread.sleep(16L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return false
                    }
                    waits++
                }
                if (isCancelled()) return false

                val x0 = xStarts[tx]
                val copyW = minOf(tile, srcW - x0) * SCALE

                val tPack = System.nanoTime()
                sess.inputBuffer.rewind()
                val packed = NativeUpscaler.nativePackQnnTile(
                    srcBitmap = srcBitmap,
                    dstDirectBuffer = sess.inputBuffer,
                    startX = x0 - PAD,
                    startY = y0 - PAD,
                    inDim = inDim,
                    format = format,
                )
                packNs += (System.nanoTime() - tPack)
                if (!packed) {
                    Log.e(TAG, "nativePackQnnTile failed at ($tx,$ty) fmt=$format")
                    return false
                }

                val tInfer = System.nanoTime()
                val tensor = when (format) {
                    FMT_U8_NHWC_RGB, FMT_U8_NHWC_Y -> {
                        sess.inputBuffer.rewind()
                        OnnxTensor.createTensor(ortEnv, sess.inputBuffer, sess.inputShape, OnnxJavaType.UINT8)
                    }
                    else -> {
                        sess.inputBuffer.rewind()
                        OnnxTensor.createTensor(ortEnv, sess.inputBuffer.asFloatBuffer(), sess.inputShape)
                    }
                }

                try {
                    sess.session.run(Collections.singletonMap(sess.inputName, tensor)).use { result ->
                        inferNs += (System.nanoTime() - tInfer)
                        if (isCancelled()) return false

                        val tUnpack = System.nanoTime()
                        val outTensor = result[0] as OnnxTensor
                        val rawOut = outTensor.byteBuffer
                        val directOut = if (rawOut.isDirect && rawOut.position() == 0) {
                            rawOut
                        } else {
                            sess.outputBuffer.clear()
                            sess.outputBuffer.put(rawOut)
                            sess.outputBuffer.flip()
                            sess.outputBuffer
                        }
                        val ok = NativeUpscaler.nativeUnpackQnnTile(
                            srcDirectBuffer = directOut,
                            srcOrigBitmap = if (format == FMT_U8_NHWC_Y && preserveTint) srcBitmap else null,
                            dstBitmap = dstBitmap,
                            outDim = outDim,
                            cropX = PAD * SCALE,
                            cropY = PAD * SCALE,
                            dstX0 = x0 * SCALE,
                            dstY0 = y0 * SCALE,
                            copyW = copyW,
                            copyH = copyH,
                            format = format,
                            preserveTint = preserveTint,
                        )
                        unpackNs += (System.nanoTime() - tUnpack)
                        if (!ok) {
                            Log.e(TAG, "nativeUnpackQnnTile failed at ($tx,$ty) fmt=$format isDirect=${rawOut.isDirect}")
                            return false
                        }
                    }
                } finally {
                    tensor.close()
                }
            }
        }

        if (isCancelled()) return false
        val totalMs = (System.nanoTime() - startNs) / 1_000_000L
        val inferMs = inferNs / 1_000_000L
        val packMs = packNs / 1_000_000L
        val unpackMs = unpackNs / 1_000_000L
        Log.i(
            TAG,
            "QNN HTP [${model.name}] ${srcW}x${srcH} -> ${dstW}x${dstH} ($totalTiles tiles of ${inDim}x${inDim}) " +
                "in ${totalMs}ms (infer=${inferMs}ms [${inferMs / totalTiles}ms/tile], pack=${packMs}ms, unpack=${unpackMs}ms)",
        )
        return true
    }

    /**
     * Generates tile start coordinates along one axis. When the trailing tile would overhang
     * the image boundary and [length] > [tile], shifts it inward to `length - tile` so edge
     * tiles run on real pixels instead of edge-replicated padding.
     */
    internal fun buildShiftedTileStarts(length: Int, tile: Int): IntArray {
        if (length <= tile) return intArrayOf(0)
        val count = (length + tile - 1) / tile
        return IntArray(count) { i ->
            val start = i * tile
            if (start + tile > length) length - tile else start
        }
    }

    fun releaseLocked() {
        sessions.values.forEach { cur ->
            runCatching { cur.session.close() }
        }
        sessions.clear()
    }
}
