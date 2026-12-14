package chimahon.upscaler

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import java.io.File

/**
 * Ultra-fast detect-only wrapper around Paddle's `manga_det_fp16` DBNet model running on
 * Chimahon's existing Vulkan/FP16 `libncnn.so` — completely skipping Paddle's ~300–900ms
 * recognition pass when Hayai OCR v2.7 is doing the recognition.
 */
object MangaTextDetector {
    private const val TAG = "MangaTextDetector"
    private const val PADDLE_DIR = "paddle_ocr"
    private const val DET_PARAM = "manga_det_fp16.param"
    private const val DET_BIN = "manga_det_fp16.bin"

    data class DetectedBox(
        val left: Double,
        val top: Double,
        val right: Double,
        val bottom: Double,
        val isVertical: Boolean,
    )

    @Volatile
    private var initialized = false

    private val lock = Any()

    fun isModelAvailable(context: Context): Boolean {
        val dir = File(context.applicationContext.filesDir, PADDLE_DIR)
        return File(dir, DET_PARAM).let { it.isFile && it.length() > 0L } &&
            File(dir, DET_BIN).let { it.isFile && it.length() > 0L }
    }

    fun ensureInit(context: Context): Boolean = synchronized(lock) {
        if (initialized) return true
        if (!NativeUpscaler.isLoaded) {
            Log.w(TAG, "libchimahon_upscaler.so not loaded")
            return false
        }
        val dir = File(context.applicationContext.filesDir, PADDLE_DIR)
        val param = File(dir, DET_PARAM)
        val bin = File(dir, DET_BIN)
        if (!param.isFile || !bin.isFile) return false

        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        initialized = nativeInit(param.absolutePath, bin.absolutePath, threads)
        initialized
    }

    fun detectBoxes(
        context: Context,
        bitmap: Bitmap,
        maxSideLen: Int = 1024,
        thresh: Float = 0.15f,
        boxThresh: Float = 0.25f,
        unclipRatio: Float = 1.40f,
    ): List<DetectedBox> = synchronized(lock) {
        if (!ensureInit(context)) return emptyList()

        val software = if (bitmap.config == Bitmap.Config.ARGB_8888) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return emptyList()
        }
        val raw = try {
            nativeDetect(software, maxSideLen, thresh, boxThresh, unclipRatio)
        } finally {
            if (software !== bitmap) software.recycle()
        } ?: return emptyList()

        val count = raw.size / 5
        if (count == 0) return emptyList()
        buildList(count) {
            for (i in 0 until count) {
                val base = i * 5
                add(
                    DetectedBox(
                        left = raw[base].toDouble(),
                        top = raw[base + 1].toDouble(),
                        right = raw[base + 2].toDouble(),
                        bottom = raw[base + 3].toDouble(),
                        isVertical = raw[base + 4] > 0.5f,
                    ),
                )
            }
        }
    }

    fun release() = synchronized(lock) {
        if (initialized) {
            nativeRelease()
            initialized = false
        }
    }

    private external fun nativeInit(paramPath: String, binPath: String, numThreads: Int): Boolean
    private external fun nativeDetect(
        bitmap: Bitmap,
        maxSideLen: Int,
        thresh: Float,
        boxThresh: Float,
        unclipRatio: Float,
    ): FloatArray?

    private external fun nativeRelease()
}
