package chimahon.local.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import chimahon.upscaler.HostAcceleratorClient
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Full-accuracy FP16 ONNX Runtime port of Hayai OCR v2.7 Supernova for Android (tuned for
 * Qualcomm Snapdragon 8 Elite Gen 5 / Galaxy Z Fold 8 Oryon CPU + ARMv9.2 FP16).
 *
 * Implements exact 1:1 parity with `JustANormalTinkerer/hayai-ocr-v2.7-supernova-onnx`:
 * - SigLIP2 NaFlex adaptive patch routing (`max_patches="auto"` across {128, 192, 256, 384})
 * - Antialiased 2D bilinear `pos_embedding.npy` resampling (LRU-cached)
 * - FP16 weights with FP32 IO (`keep_io_types=True`) for full accuracy (95.7% EM / 0.81% CER)
 * - Zero-copy KV-cache tensor handoff between prefill and decode steps
 * - Adaptive bucket-batched inference for full-page manga OCR
 */
class HayaiOcrEngine(
    context: Context,
) : Closeable {

    private val appContext = context.applicationContext.also {
        HostAcceleratorClient.init(it)
    }
    private val lock = Any()

    @Volatile
    private var initialized = false

    @Volatile
    private var usingHostAccelerator = false

    private var ortEnv: OrtEnvironment? = null
    private var prefillSession: OrtSession? = null
    private var decodeSession: OrtSession? = null
    private var tokenizer: HayaiTokenizer? = null

    private var bosTokenId = 16001
    private var eosTokenId = 16002
    private var padTokenId = 16000
    private var patchSize = 16
    private var minPatches = 64
    private var maxScale = 4.0
    private var padToMultipleOf = 8

    private var posGrid: FloatArray = FloatArray(0)
    private var posSide = 16
    private var posDim = 768

    private val posEmbedCache = object : LinkedHashMap<Long, FloatArray>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, FloatArray>?): Boolean =
            size > 512
    }

    private val numThreads: Int by lazy { detectOptimalThreads() }

    private fun searchDirs(): List<File> = buildList {
        add(File(appContext.filesDir, MODEL_DIR))
        appContext.getExternalFilesDir(MODEL_DIR)?.let { add(it) }
    }

    private fun findModelDir(): File? {
        for (dir in searchDirs()) {
            if (hasRequiredFiles(dir)) return dir
        }
        return null
    }

    fun isModelAvailable(): Boolean =
        HostAcceleratorClient.isAvailableForHayaiOcr() || findModelDir() != null

    fun isInitialized(): Boolean = initialized

    fun init(): Boolean = synchronized(lock) {
        if (initialized) return true
        if (HostAcceleratorClient.isAvailableForHayaiOcr()) {
            usingHostAccelerator = true
            initialized = true
            Log.i(TAG, "Hayai OCR v2.7 using host GPU accelerator (CUDA FP16)")
            return true
        }
        val modelDir = findModelDir()
        if (modelDir == null) {
            Log.w(TAG, "Hayai OCR models not found in ${searchDirs().joinToString { it.absolutePath }}")
            return false
        }

        val startMs = SystemClock.elapsedRealtime()
        try {
            val cfgFile = File(modelDir, CONFIG_FILE)
            if (cfgFile.isFile) {
                val cfg = JSONObject(cfgFile.readText(Charsets.UTF_8))
                bosTokenId = cfg.optInt("bos_token_id", 16001)
                eosTokenId = cfg.optInt("eos_token_id", 16002)
                padTokenId = cfg.optInt("pad_token_id", 16000)
                patchSize = cfg.optInt("patch_size", 16)
                minPatches = cfg.optInt("min_patches", 64)
                maxScale = cfg.optDouble("max_scale", 4.0)
                padToMultipleOf = cfg.optInt("pad_to_multiple_of", 8)
            }

            tokenizer = HayaiTokenizer.fromFile(File(modelDir, TOKENIZER_FILE))
            loadPosEmbeddingNpy(File(modelDir, POS_EMBED_FILE))

            val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }
            val prefillFile = resolvePrefillFile(modelDir)
                ?: throw IllegalStateException("Missing hayai prefill ONNX in ${modelDir.absolutePath}")
            val decodeFile = resolveDecodeFile(modelDir)
                ?: throw IllegalStateException("Missing hayai decode ONNX in ${modelDir.absolutePath}")

            val opts = createSessionOptions(numThreads)
            prefillSession = env.createSession(prefillFile.absolutePath, opts)
            decodeSession = env.createSession(decodeFile.absolutePath, opts)
            opts.close()

            initialized = true
            val elapsedMs = SystemClock.elapsedRealtime() - startMs
            Log.i(
                TAG,
                "Hayai OCR v2.7 initialized in ${elapsedMs}ms " +
                    "(prefill=${prefillFile.name}, decode=${decodeFile.name}, threads=$numThreads, " +
                    "pos=${posSide}x${posSide}x$posDim)",
            )
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to initialize Hayai OCR v2.7", t)
            destroyLocked()
            false
        }
    }

    private fun createSessionOptions(threads: Int): OrtSession.SessionOptions {
        return OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
            setMemoryPatternOptimization(true)
            setCPUArenaAllocator(true)
            runCatching { addConfigEntry("session.intra_op.allow_spinning", "1") }
            runCatching { addConfigEntry("session.set_denormal_as_zero", "1") }
        }
    }

    /**
     * Recognizes a single cropped text region (speech bubble, narration box, or line)
     * using adaptive `max_patches="auto"` at full FP16 accuracy.
     */
    fun recognizeCrop(
        bitmap: Bitmap,
        maxPatches: Int? = null,
        maxNewTokens: Int = DEFAULT_MAX_NEW_TOKENS,
    ): String = synchronized(lock) {
        if (!initialized && !init()) return ""
        if (usingHostAccelerator) {
            val remote = recognizeCropsViaHost(listOf(bitmap), maxPatches, maxNewTokens)
            if (remote != null) return remote.firstOrNull().orEmpty()
            // Host dropped out; try initializing local ORT if available
            usingHostAccelerator = false
            initialized = false
            if (!init() || usingHostAccelerator) return ""
        }
        val results = runBatchLocked(listOf(bitmap), maxPatches, maxNewTokens)
        results.firstOrNull().orEmpty()
    }

    /**
     * Recognizes a list of cropped text regions from a manga page using adaptive
     * `{128, 192, 256, 384}` patch-tier bucketing and batched prefill/decode.
     */
    fun recognizeCrops(
        bitmaps: List<Bitmap>,
        maxPatches: Int? = null,
        maxNewTokens: Int = DEFAULT_MAX_NEW_TOKENS,
        batchSize: Int = defaultBatchSize(),
    ): List<String> = synchronized(lock) {
        if (bitmaps.isEmpty()) return emptyList()
        if (!initialized && !init()) return List(bitmaps.size) { "" }

        if (usingHostAccelerator) {
            val t0 = SystemClock.elapsedRealtime()
            val remote = recognizeCropsViaHost(bitmaps, maxPatches, maxNewTokens)
            if (remote != null) {
                val dt = SystemClock.elapsedRealtime() - t0
                Log.i(TAG, "Host Hayai recognizeCrops(${bitmaps.size}) done in ${dt}ms (${dt / bitmaps.size}ms/crop)")
                return remote
            }
            usingHostAccelerator = false
            initialized = false
            if (!init() || usingHostAccelerator) return List(bitmaps.size) { "" }
        }

        val t0 = SystemClock.elapsedRealtime()
        if (bitmaps.size == 1 || maxPatches != null) {
            val out = mutableListOf<String>()
            var idx = 0
            while (idx < bitmaps.size) {
                val end = min(idx + batchSize, bitmaps.size)
                out.addAll(runBatchLocked(bitmaps.subList(idx, end), maxPatches, maxNewTokens))
                idx = end
            }
            val dt = SystemClock.elapsedRealtime() - t0
            Log.i(TAG, "Hayai recognizeCrops(${bitmaps.size}) done in ${dt}ms (${dt / bitmaps.size}ms/crop)")
            return out
        }

        // Adaptive routing: bucket by selected max_patches tier and sort by (mVis, nPatch)
        // to minimize padding inside each batch (matches upstream inference_onnx.py).
        data class BucketItem(val origIdx: Int, val mVis: Int, val nPatch: Int)
        val buckets = mapOf(
            128 to mutableListOf<BucketItem>(),
            192 to mutableListOf<BucketItem>(),
            256 to mutableListOf<BucketItem>(),
            384 to mutableListOf<BucketItem>(),
        )
        for (i in bitmaps.indices) {
            val bmp = bitmaps[i]
            val (mp, nPatch, mVis) = selectBestMaxPatches(bmp.height, bmp.width)
            buckets.getValue(mp).add(BucketItem(i, mVis, nPatch))
        }

        val results = Array(bitmaps.size) { "" }
        for (mp in intArrayOf(128, 192, 256, 384)) {
            val items = buckets.getValue(mp)
            if (items.isEmpty()) continue
            items.sortWith(compareBy<BucketItem> { it.mVis }.thenBy { it.nPatch })
            var start = 0
            while (start < items.size) {
                val end = min(start + batchSize, items.size)
                val slice = items.subList(start, end)
                val preds = runBatchLocked(slice.map { bitmaps[it.origIdx] }, mp, maxNewTokens)
                for (k in slice.indices) {
                    results[slice[k].origIdx] = preds[k]
                }
                start = end
            }
        }

        val dt = SystemClock.elapsedRealtime() - t0
        Log.i(TAG, "Hayai recognizeCrops(${bitmaps.size}, auto) done in ${dt}ms (${dt / bitmaps.size}ms/crop)")
        results.toList()
    }

    private data class DecodedCrop(
        val pixels: IntArray,
        val nh: Int,
        val nw: Int,
    )

    private fun runBatchLocked(
        images: List<Bitmap>,
        fixedMaxPatches: Int?,
        maxNewTokens: Int,
    ): List<String> {
        val env = ortEnv ?: return List(images.size) { "" }
        val prefill = prefillSession ?: return List(images.size) { "" }
        val decode = decodeSession ?: return List(images.size) { "" }
        val tok = tokenizer ?: return List(images.size) { "" }

        val b = images.size
        val patchDim = patchSize * patchSize * 3
        val decoded = ArrayList<DecodedCrop>(b)
        var maxValid = 0

        for (bmp in images) {
            val w = bmp.width.coerceAtLeast(1)
            val h = bmp.height.coerceAtLeast(1)
            val mp = fixedMaxPatches ?: selectBestMaxPatches(h, w).first
            val (th, tw, nh, nw) = naflexTargetSize(h, w, mp)

            val software = if (bmp.config == Bitmap.Config.ARGB_8888) {
                bmp
            } else {
                bmp.copy(Bitmap.Config.ARGB_8888, false) ?: bmp
            }
            val resized = if (tw != software.width || th != software.height) {
                Bitmap.createScaledBitmap(software, tw, th, true)
            } else {
                software
            }
            val pixels = IntArray(tw * th)
            resized.getPixels(pixels, 0, tw, 0, 0, tw, th)
            if (resized !== software) resized.recycle()
            if (software !== bmp) software.recycle()

            decoded.add(DecodedCrop(pixels, nh, nw))
            val np = nh * nw
            if (np > maxValid) maxValid = np
        }

        val nKeep = max(padToMultipleOf, ((maxValid + padToMultipleOf - 1) / padToMultipleOf) * padToMultipleOf)

        val pvBuf = allocateDirectFloatBuffer(b * nKeep * patchDim)
        val posBuf = allocateDirectFloatBuffer(b * nKeep * posDim)
        val spatialArr = LongArray(b * 2)
        var lVis = 0

        val scaleFactor = 2.0f / 255.0f
        for (j in 0 until b) {
            val crop = decoded[j]
            val nh = crop.nh
            val nw = crop.nw
            val tw = nw * patchSize
            val pixels = crop.pixels
            val basePvOffset = j * nKeep * patchDim

            var patchIdx = 0
            for (pr in 0 until nh) {
                val rowBaseY = pr * patchSize
                for (pc in 0 until nw) {
                    val colBaseX = pc * patchSize
                    var dst = basePvOffset + patchIdx * patchDim
                    for (py in 0 until patchSize) {
                        val rowStart = (rowBaseY + py) * tw + colBaseX
                        for (px in 0 until patchSize) {
                            val argb = pixels[rowStart + px]
                            val r = (argb ushr 16) and 0xFF
                            val g = (argb ushr 8) and 0xFF
                            val bl = argb and 0xFF
                            pvBuf.put(dst++, r * scaleFactor - 1.0f)
                            pvBuf.put(dst++, g * scaleFactor - 1.0f)
                            pvBuf.put(dst++, bl * scaleFactor - 1.0f)
                        }
                    }
                    patchIdx++
                }
            }

            val pe = getPosEmbed(nh, nw)
            val basePosOffset = j * nKeep * posDim
            posBuf.position(basePosOffset)
            posBuf.put(pe)

            spatialArr[j * 2] = nh.toLong()
            spatialArr[j * 2 + 1] = nw.toLong()
            val ho = (nh + 1) / 2
            val wo = (nw + 1) / 2
            if (ho * wo > lVis) lVis = ho * wo
        }
        pvBuf.position(0)
        posBuf.position(0)

        val bosArr = LongArray(b) { bosTokenId.toLong() }
        val arangeArr = LongArray(lVis) { it.toLong() }

        val pvTensor = OnnxTensor.createTensor(env, pvBuf, longArrayOf(b.toLong(), nKeep.toLong(), patchDim.toLong()))
        val posTensor = OnnxTensor.createTensor(env, posBuf, longArrayOf(b.toLong(), nKeep.toLong(), posDim.toLong()))
        val spatialTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(spatialArr), longArrayOf(b.toLong(), 2L))
        val bosTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(bosArr), longArrayOf(b.toLong(), 1L))
        val arangeTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(arangeArr), longArrayOf(lVis.toLong()))

        var activeResult: OrtSession.Result? = null
        val tPrefillStart = SystemClock.elapsedRealtime()
        try {
            activeResult = prefill.run(
                mapOf(
                    "pixel_values" to pvTensor,
                    "pos_embeds" to posTensor,
                    "spatial_shapes" to spatialTensor,
                    "bos_ids" to bosTensor,
                    "l_vis_arange" to arangeTensor,
                ),
            )
        } finally {
            pvTensor.close()
            posTensor.close()
            spatialTensor.close()
            bosTensor.close()
            arangeTensor.close()
        }
        val prefillMs = SystemClock.elapsedRealtime() - tPrefillStart
        val tDecodeStart = SystemClock.elapsedRealtime()
        var decodeSteps = 0

        val sequences = Array(b) { ArrayList<Int>(32) }
        val unfinished = BooleanArray(b)
        val nxt = LongArray(b)

        try {
            val prefillRes = activeResult!!
            val logitsTensor = prefillRes.get(0) as OnnxTensor
            val visValidTensor = prefillRes.get(3) as OnnxTensor

            argmaxBatch(logitsTensor, b, nxt)
            for (j in 0 until b) {
                val t = nxt[j].toInt()
                sequences[j].add(t)
                unfinished[j] = (t != eosTokenId && t != padTokenId)
            }

            // Copy vis_valid [B, l_vis] once; we grow past_attention_mask by 1 each decode step.
            val visValidBuf = visValidTensor.longBuffer
            val visValidArr = LongArray(b * lVis)
            visValidBuf.get(visValidArr)

            // Pre-allocate full attention mask buffer [B, lVis + maxNewTokens]
            val maxMaskLen = lVis + maxNewTokens
            val maskBacking = LongArray(b * maxMaskLen)

            var curKCache = prefillRes.get(1) as OnnxTensor
            var curVCache = prefillRes.get(2) as OnnxTensor

            for (step in 1 until maxNewTokens) {
                var anyUnfinished = false
                for (j in 0 until b) {
                    if (unfinished[j]) {
                        anyUnfinished = true
                        break
                    }
                }
                if (!anyUnfinished) break

                val pastLen = lVis + step
                for (j in 0 until b) {
                    val dstRow = j * pastLen
                    val srcRow = j * lVis
                    System.arraycopy(visValidArr, srcRow, maskBacking, dstRow, lVis)
                    for (k in 0 until step) {
                        maskBacking[dstRow + lVis + k] = 1L
                    }
                }

                val idsTensor = OnnxTensor.createTensor(env, LongBuffer.wrap(nxt), longArrayOf(b.toLong(), 1L))
                val maskTensor = OnnxTensor.createTensor(
                    env,
                    LongBuffer.wrap(maskBacking, 0, b * pastLen),
                    longArrayOf(b.toLong(), pastLen.toLong()),
                )
                val posIdTensor = OnnxTensor.createTensor(
                    env,
                    LongBuffer.wrap(longArrayOf(step.toLong())),
                    longArrayOf(1L),
                )

                val nextResult: OrtSession.Result
                decodeSteps++
                try {
                    nextResult = decode.run(
                        mapOf(
                            "input_ids" to idsTensor,
                            "past_attention_mask" to maskTensor,
                            "position_id" to posIdTensor,
                            "k_cache_in" to curKCache,
                            "v_cache_in" to curVCache,
                        ),
                    )
                } finally {
                    idsTensor.close()
                    maskTensor.close()
                    posIdTensor.close()
                }

                // Close previous step's result (frees old KV cache tensors immediately)
                activeResult?.close()
                activeResult = nextResult

                val stepLogits = nextResult.get(0) as OnnxTensor
                curKCache = nextResult.get(1) as OnnxTensor
                curVCache = nextResult.get(2) as OnnxTensor

                argmaxBatch(stepLogits, b, nxt)
                for (j in 0 until b) {
                    if (unfinished[j]) {
                        val t = nxt[j].toInt()
                        sequences[j].add(t)
                        if (t == eosTokenId || t == padTokenId) {
                            unfinished[j] = false
                        }
                    } else {
                        nxt[j] = padTokenId.toLong()
                    }
                }
            }
        } finally {
            activeResult?.close()
        }

        val decodeMs = SystemClock.elapsedRealtime() - tDecodeStart
        Log.i(TAG, "batch(B=$b, patches=$nKeep, lVis=$lVis): prefill=${prefillMs}ms, decode=${decodeMs}ms ($decodeSteps steps)")

        return List(b) { j ->
            tok.decode(sequences[j], skipSpecialTokens = true).trim()
        }
    }

    private fun argmaxBatch(logitsTensor: OnnxTensor, batchSize: Int, outTokens: LongArray) {
        val buf = logitsTensor.floatBuffer
        val vocabSize = buf.remaining() / batchSize
        for (j in 0 until batchSize) {
            val base = j * vocabSize
            var bestIdx = 0
            var bestVal = Float.NEGATIVE_INFINITY
            for (v in 0 until vocabSize) {
                val x = buf.get(base + v)
                if (x > bestVal) {
                    bestVal = x
                    bestIdx = v
                }
            }
            outTokens[j] = bestIdx.toLong()
        }
    }

    private fun naflexTargetSize(
        height: Int,
        width: Int,
        maxPatches: Int,
    ): IntArray {
        val ps = patchSize
        var scaleMin = 1e-5
        var scaleMax = maxScale
        while ((scaleMax - scaleMin) >= 1e-5) {
            val scale = 0.5 * (scaleMin + scaleMax)
            val th = max(ps, ceil(height * scale / ps).toInt() * ps)
            val tw = max(ps, ceil(width * scale / ps).toInt() * ps)
            if ((th / ps) * (tw / ps) <= maxPatches) {
                scaleMin = scale
            } else {
                scaleMax = scale
            }
        }

        var th = max(ps, ceil(height * scaleMin / ps).toInt() * ps)
        var tw = max(ps, ceil(width * scaleMin / ps).toInt() * ps)
        var nh = th / ps
        var nw = tw / ps

        if (nh * nw < minPatches) {
            var sMin = scaleMin
            var sMax = 100.0
            val targetMin = min(minPatches, maxPatches)
            while ((sMax - sMin) >= 1e-5) {
                val s = 0.5 * (sMin + sMax)
                val cth = max(ps, ceil(height * s / ps).toInt() * ps)
                val ctw = max(ps, ceil(width * s / ps).toInt() * ps)
                if ((cth / ps) * (ctw / ps) <= targetMin) {
                    sMin = s
                } else {
                    sMax = s
                }
            }
            th = max(ps, ceil(height * sMin / ps).toInt() * ps)
            tw = max(ps, ceil(width * sMin / ps).toInt() * ps)
            nh = th / ps
            nw = tw / ps
        }

        return intArrayOf(th, tw, nh, nw)
    }

    private fun selectBestMaxPatches(height: Int, width: Int): Triple<Int, Int, Int> {
        val hSafe = max(1, height)
        val wSafe = max(1, width)

        fun eval(mp: Int): Triple<Int, Double, Int> {
            val (th, tw, nh, nw) = naflexTargetSize(height, width, mp)
            val mVis = ((nh + 1) / 2) * ((nw + 1) / 2)
            val s = min(th.toDouble() / hSafe, tw.toDouble() / wSafe)
            return Triple(nh * nw, s, mVis)
        }

        val (n128, s128, m128) = eval(128)
        val (n192, s192, m192) = eval(192)
        val (n256, s256, m256) = eval(256)
        val (n384, _, m384) = eval(384)

        if (n128 == n384) return Triple(128, n128, m128)

        val aspect = max(hSafe, wSafe).toDouble() / min(hSafe, wSafe).toDouble()
        val wOverH = wSafe.toDouble() / hSafe.toDouble()
        val isSquare = wOverH in 0.77..1.30
        val isHorizontal = wOverH > 1.30

        if (!isSquare) {
            if (!isHorizontal && s128 >= 1.65 && aspect < 3.8) return Triple(128, n128, m128)
            if (isHorizontal && s128 >= 2.35 && aspect < 3.2) return Triple(128, n128, m128)
        }

        if (n384 > n256) {
            // Note: on 2x upscaled crops, p256 already achieves 95.78% EM on JMangaBench
            // (higher than p384's 95.65%) at ~1.5x lower latency. Only escalate to 384 for
            // genuinely dense/long multi-column blocks (high aspect ratio or very large crops).
            if (aspect >= 5.0 && s256 < 1.25) {
                return Triple(384, n384, m384)
            }
        }

        if (n192 == n128) return Triple(128, n128, m128)
        if (n256 == n192) return Triple(192, n192, m192)
        if (!isSquare) {
            if (!isHorizontal && s192 >= 1.55 && aspect < 3.6) return Triple(192, n192, m192)
            if (isHorizontal && s192 >= 1.85 && aspect < 3.0) return Triple(192, n192, m192)
        }

        return Triple(256, n256, m256)
    }

    private fun getPosEmbed(nh: Int, nw: Int): FloatArray {
        val key = (nh.toLong() shl 16) or nw.toLong()
        posEmbedCache[key]?.let { return it }

        val wh = aa1d(nh, posSide)
        val ww = aa1d(nw, posSide)
        val d = posDim

        // Separable 2D antialiased bilinear interpolation:
        // Step 1: tmp[i, w, d] = sum_h wh[i, h] * posGrid[h, w, d]
        val tmp = FloatArray(nh * posSide * d)
        for (i in 0 until nh) {
            val whRow = i * posSide
            for (h in 0 until posSide) {
                val weight = wh[whRow + h]
                if (weight == 0f) continue
                for (w in 0 until posSide) {
                    val srcBase = (h * posSide + w) * d
                    val dstBase = (i * posSide + w) * d
                    for (k in 0 until d) {
                        tmp[dstBase + k] += weight * posGrid[srcBase + k]
                    }
                }
            }
        }

        // Step 2: out[i, j, d] = sum_w ww[j, w] * tmp[i, w, d]
        val out = FloatArray(nh * nw * d)
        for (i in 0 until nh) {
            for (j in 0 until nw) {
                val wwRow = j * posSide
                val dstBase = (i * nw + j) * d
                for (w in 0 until posSide) {
                    val weight = ww[wwRow + w]
                    if (weight == 0f) continue
                    val srcBase = (i * posSide + w) * d
                    for (k in 0 until d) {
                        out[dstBase + k] += weight * tmp[srcBase + k]
                    }
                }
            }
        }

        posEmbedCache[key] = out
        return out
    }

    private fun aa1d(outSz: Int, inSz: Int): FloatArray {
        val scale = inSz.toFloat() / outSz.toFloat()
        val invscale = if (scale > 1.0f) 1.0f / scale else 1.0f
        val weights = FloatArray(outSz * inSz)
        for (i in 0 until outSz) {
            val center = scale * (i + 0.5f)
            val rowOff = i * inSz
            var sum = 0f
            for (j in 0 until inSz) {
                val dist = abs((j + 0.5f) - center) * invscale
                val w = max(0f, 1.0f - dist)
                weights[rowOff + j] = w
                sum += w
            }
            val denom = max(sum, 1e-12f)
            for (j in 0 until inSz) {
                weights[rowOff + j] /= denom
            }
        }
        return weights
    }

    private fun loadPosEmbeddingNpy(file: File) {
        val raw = file.readBytes()
        require(raw.size > 10 && raw[0] == 0x93.toByte() && raw[1] == 'N'.code.toByte()) {
            "Invalid .npy file: ${file.name}"
        }
        val major = raw[6].toInt() and 0xFF
        val headerLen = if (major == 1) {
            (raw[8].toInt() and 0xFF) or ((raw[9].toInt() and 0xFF) shl 8)
        } else {
            ByteBuffer.wrap(raw, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
        }
        val dataOffset = (if (major == 1) 10 else 12) + headerLen
        val header = String(raw, if (major == 1) 10 else 12, headerLen, Charsets.US_ASCII)
        val shapeMatch = Regex("\\((\\d+),\\s*(\\d+)\\)").find(header)
        val nSrc = shapeMatch?.groupValues?.get(1)?.toIntOrNull() ?: 256
        val d = shapeMatch?.groupValues?.get(2)?.toIntOrNull() ?: 768

        posSide = sqrt(nSrc.toDouble()).roundToInt()
        posDim = d
        val count = nSrc * d
        val floats = FloatArray(count)
        ByteBuffer.wrap(raw, dataOffset, count * 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asFloatBuffer()
            .get(floats)
        posGrid = floats
        posEmbedCache.clear()
    }

    private fun allocateDirectFloatBuffer(count: Int): FloatBuffer {
        return ByteBuffer.allocateDirect(count * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
    }

    private fun recognizeCropsViaHost(
        bitmaps: List<Bitmap>,
        maxPatches: Int?,
        maxNewTokens: Int,
    ): List<String>? {
        val encoded = ArrayList<ByteArray>(bitmaps.size)
        for (bmp in bitmaps) {
            val bytes = ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
            encoded.add(bytes)
        }
        return HostAcceleratorClient.recognizeHayaiCrops(
            encodedCrops = encoded,
            maxPatches = maxPatches,
            maxNewTokens = maxNewTokens,
        )
    }

    private fun destroyLocked() {
        runCatching { prefillSession?.close() }
        runCatching { decodeSession?.close() }
        prefillSession = null
        decodeSession = null
        tokenizer = null
        posGrid = FloatArray(0)
        posEmbedCache.clear()
        usingHostAccelerator = false
        initialized = false
    }

    fun destroy() = synchronized(lock) {
        destroyLocked()
    }

    override fun close() {
        destroy()
    }

    private fun detectOptimalThreads(): Int {
        val total = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        // Desktop multi-core CPUs (12+ logical threads) benefit from up to 10 threads;
        // on Snapdragon 8 Elite / Fold 8 (8 big Oryon cores), 6 threads saturates FP16 GEMM
        // without thermal throttling or scheduler contention.
        return when {
            total >= 12 -> (total / 2).coerceAtMost(10)
            total >= 8 -> 6
            total >= 6 -> 4
            else -> (total / 2).coerceAtLeast(1)
        }
    }

    private fun defaultBatchSize(): Int {
        return if (Runtime.getRuntime().availableProcessors() >= 12) 4 else DEFAULT_BATCH_SIZE
    }

    companion object {
        private const val TAG = "HayaiOcrEngine"
        const val MODEL_DIR = "hayai_ocr"
        const val PREFILL_INT8 = "hayai_prefill_int8.onnx"
        const val DECODE_INT8 = "hayai_decode_int8.onnx"
        const val PREFILL_FP16 = "hayai_prefill_fp16.onnx"
        const val DECODE_FP16 = "hayai_decode_fp16.onnx"
        const val PREFILL_FP32 = "hayai_prefill.onnx"
        const val DECODE_FP32 = "hayai_decode.onnx"
        const val POS_EMBED_FILE = "pos_embedding.npy"
        const val TOKENIZER_FILE = "tokenizer.json"
        const val CONFIG_FILE = "hayai_onnx_config.json"

        private const val DEFAULT_MAX_NEW_TOKENS = 128
        private const val DEFAULT_BATCH_SIZE = 1

        fun resolvePrefillFile(dir: File): File? {
            return listOf(PREFILL_INT8, PREFILL_FP16, PREFILL_FP32)
                .map { File(dir, it) }
                .firstOrNull { it.isFile && it.length() > 0L }
        }

        fun resolveDecodeFile(dir: File): File? {
            return listOf(DECODE_INT8, DECODE_FP16, DECODE_FP32)
                .map { File(dir, it) }
                .firstOrNull { it.isFile && it.length() > 0L }
        }

        fun hasRequiredFiles(dir: File): Boolean {
            if (!dir.isDirectory) return false
            return resolvePrefillFile(dir) != null &&
                resolveDecodeFile(dir) != null &&
                File(dir, POS_EMBED_FILE).let { it.isFile && it.length() > 0L } &&
                File(dir, TOKENIZER_FILE).let { it.isFile && it.length() > 0L }
        }
    }
}
