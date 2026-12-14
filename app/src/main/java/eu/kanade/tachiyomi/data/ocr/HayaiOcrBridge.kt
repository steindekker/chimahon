package eu.kanade.tachiyomi.data.ocr

import android.content.Context
import android.graphics.Bitmap
import eu.kanade.tachiyomi.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

/**
 * Bridge to `chimahon.local.ocr.HayaiOcrEngine` (Hayai OCR v2.7 Supernova FP16 ONNX).
 * Uses reflection so builds without `:chimahon-local-ocr` still compile cleanly.
 */
class HayaiOcrBridge(private val context: Context) {

    private var engine: Any? = null
    private val engineMutex = Mutex()

    val isAvailable: Boolean get() = BuildConfig.HAS_LOCAL_OCR

    @Volatile
    var isInitialized: Boolean = false
        private set

    @Synchronized
    fun init(): Boolean {
        if (!isAvailable) return false
        if (isInitialized) return true

        try {
            val clazz = Class.forName("chimahon.local.ocr.HayaiOcrEngine")
            val constructor = clazz.getConstructor(Context::class.java)
            val instance = constructor.newInstance(context)
            val initMethod = clazz.getMethod("init")
            val ok = initMethod.invoke(instance) as Boolean
            if (ok) {
                engine = instance
                isInitialized = true
                logcat { "HayaiOcrBridge: HayaiOcrEngine initialized successfully" }
            } else {
                logcat(LogPriority.WARN) { "HayaiOcrBridge: HayaiOcrEngine.init() returned false" }
            }
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "HayaiOcrBridge: failed to init HayaiOcrEngine" }
        }
        return isInitialized
    }

    suspend fun recognizeCrop(bitmap: Bitmap): String = engineMutex.withLock {
        withContext(Dispatchers.Default) {
            if (!isInitialized && !init()) return@withContext ""
            val inst = engine ?: return@withContext ""
            try {
                val method = inst.javaClass.getMethod(
                    "recognizeCrop",
                    Bitmap::class.java,
                    Integer::class.java,
                    Int::class.javaPrimitiveType,
                )
                (method.invoke(inst, bitmap, null, 128) as? String).orEmpty()
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "HayaiOcrBridge: recognizeCrop failed" }
                ""
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    suspend fun recognizeCrops(bitmaps: List<Bitmap>, batchSize: Int = 1): List<String> = engineMutex.withLock {
        if (bitmaps.isEmpty()) return@withLock emptyList()
        withContext(Dispatchers.Default) {
            if (!isInitialized && !init()) return@withContext List(bitmaps.size) { "" }
            val inst = engine ?: return@withContext List(bitmaps.size) { "" }
            try {
                val method = inst.javaClass.getMethod(
                    "recognizeCrops",
                    List::class.java,
                    Integer::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
                (method.invoke(inst, bitmaps, null, 128, batchSize) as? List<String>)
                    ?: List(bitmaps.size) { "" }
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "HayaiOcrBridge: recognizeCrops failed" }
                List(bitmaps.size) { "" }
            }
        }
    }

    suspend fun invalidateModels() = engineMutex.withLock { destroy() }

    @Synchronized
    fun destroy() {
        if (engine != null) {
            try {
                val destroyMethod = engine!!.javaClass.getMethod("destroy")
                destroyMethod.invoke(engine)
            } catch (_: Exception) {}
            engine = null
            isInitialized = false
        }
    }
}
