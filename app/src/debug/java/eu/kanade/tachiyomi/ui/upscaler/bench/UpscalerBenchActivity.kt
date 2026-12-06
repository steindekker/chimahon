package eu.kanade.tachiyomi.ui.upscaler.bench

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import android.widget.TextView
import chimahon.upscaler.MangaUpscaler
import chimahon.upscaler.PageColorClass
import chimahon.upscaler.UpscalePriority
import chimahon.upscaler.UpscalerModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/**
 * Debug-only on-device benchmark runner for Hexagon v81 NPU + Adreno 840 Vulkan upscalers.
 * Launch via:
 *   adb shell am start -n nl.steindekker.chimahon.dev/eu.kanade.tachiyomi.ui.upscaler.bench.UpscalerBenchActivity
 */
class UpscalerBenchActivity : Activity() {
    companion object {
        private const val TAG = "ChimahonUpscalerBench"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val tv = TextView(this).apply {
            text = "Running Chimahon Upscaler Benchmark..."
            textSize = 14f
            setPadding(32, 64, 32, 32)
        }
        setContentView(tv)

        val onlyModel = intent?.getStringExtra("model")
        val runs = intent?.getIntExtra("runs", 3) ?: 3

        scope.launch {
            val sb = StringBuilder()
            fun logLine(msg: String) {
                Log.i(TAG, msg)
                sb.appendLine(msg)
                runOnUiThread { tv.text = sb.toString() }
            }

            try {
                val benchDir = getExternalFilesDir("upscaler_bench") ?: File(filesDir, "upscaler_bench")
                benchDir.mkdirs()

                val bwFile = File(benchDir, "sample_bw.png")
                val wtFile = File(benchDir, "sample_webtoon.png")
                if (!bwFile.isFile) {
                    logLine("ERROR: push sample_bw.png to ${benchDir.absolutePath}")
                    return@launch
                }

                val bwBytes = bwFile.readBytes()
                val bwBmp = BitmapFactory.decodeByteArray(bwBytes, 0, bwBytes.size)
                val bwClass = MangaUpscaler.classifyPageColor(bwBmp)
                logLine("Input B&W: ${bwBmp.width}x${bwBmp.height}, class=$bwClass")
                bwBmp.recycle()

                val wtBytes = if (wtFile.isFile) wtFile.readBytes() else null
                if (wtBytes != null) {
                    val wtBmp = BitmapFactory.decodeByteArray(wtBytes, 0, wtBytes.size)
                    val wtClass = MangaUpscaler.classifyPageColor(wtBmp)
                    logLine("Input Webtoon: ${wtBmp.width}x${wtBmp.height}, class=$wtClass")
                    wtBmp.recycle()
                }

                // Clear disk cache for fair uncached timing
                File(cacheDir, "upscaled_pages").deleteRecursively()

                val targets = buildList {
                    if (onlyModel == null || onlyModel == "mangajanai") {
                        add(UpscalerModel.MANGAJANAI_1200P_2X to bwBytes)
                    }
                    if (onlyModel == null || onlyModel == "hoshi") {
                        add(UpscalerModel.HOSHI_RESUNET_2X to bwBytes)
                    }
                    if ((onlyModel == null || onlyModel == "webtoon") && wtBytes != null) {
                        add(UpscalerModel.ILLUSTRATIONJANAI_V3_2X to wtBytes)
                    }
                    if ((onlyModel == "realesrgan") && wtBytes != null) {
                        add(UpscalerModel.REALESRGAN_ANIME_2X to wtBytes)
                    }
                    if ((onlyModel == "webtoon_cmp") && wtBytes != null) {
                        add(UpscalerModel.REALESRGAN_ANIME_2X to wtBytes)
                        add(UpscalerModel.REALCUGAN_PRO_2X to wtBytes)
                        add(UpscalerModel.ILLUSTRATIONJANAI_V3_2X to wtBytes)
                    }
                }

                for ((model, bytes) in targets) {
                    MangaUpscaler.release()
                    val tWarm = System.nanoTime()
                    MangaUpscaler.warmUp(applicationContext, model)
                    val warmMs = (System.nanoTime() - tWarm) / 1_000_000L
                    logLine("=== ${model.name} warmUp=${warmMs}ms ===")

                    val times = mutableListOf<Long>()
                    var lastBmp: Bitmap? = null
                    for (r in 1..runs) {
                        val key = "bench_${model.name.lowercase()}_r${System.nanoTime()}"
                        val t0 = System.nanoTime()
                        val out = MangaUpscaler.upscaleToBitmap(
                            context = applicationContext,
                            inputBytes = bytes,
                            model = model,
                            cacheKey = key,
                            priority = UpscalePriority.VISIBLE,
                        )
                        val dt = (System.nanoTime() - t0) / 1_000_000L
                        if (out == null) {
                            logLine("  Run $r: FAILED (${dt}ms)")
                            continue
                        }
                        times.add(dt)
                        logLine("  Run $r: ${out.width}x${out.height} in ${dt}ms")
                        lastBmp?.recycle()
                        lastBmp = out
                    }
                    if (times.isNotEmpty()) {
                        logLine("  -> ${model.name} mean=${times.average().toInt()}ms min=${times.min()}ms")
                    }
                    lastBmp?.let { bmp ->
                        // Save sample output PNG for visual inspection
                        val outPng = File(benchDir, "out_${model.name.lowercase()}.png")
                        outPng.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }

                        // Benchmark hybrid WebP encode
                        val cls = if (model == UpscalerModel.ILLUSTRATIONJANAI_V3_2X) PageColorClass.COLOR else PageColorClass.BW
                        val tw0 = System.nanoTime()
                        val webp = MangaUpscaler.encodeHybridWebp(bmp, cls)
                        val twMs = (System.nanoTime() - tw0) / 1_000_000L
                        logLine("  Hybrid WebP ($cls): ${webp.size / 1024} KB in ${twMs}ms")

                        // Benchmark linear-light Mitchell-Netravali OLED downscaler
                        if (model == UpscalerModel.HOSHI_RESUNET_2X || model == UpscalerModel.MANGAJANAI_1200P_2X) {
                            val td0 = System.nanoTime()
                            val down = MangaUpscaler.downscaleForDisplay(bmp, 1080, 1550)
                            val tdMs = (System.nanoTime() - td0) / 1_000_000L
                            logLine("  Linear-light Mitchell downscale ${bmp.width}x${bmp.height}->1080x1550: ${tdMs}ms (ok=${down != null})")
                            down?.recycle()
                        }
                        bmp.recycle()
                    }
                }

                // Also test auto-routing a color webtoon through HOSHI_RESUNET_2X
                if (wtBytes != null && (onlyModel == null || onlyModel == "autoroute")) {
                    val t0 = System.nanoTime()
                    val routed = MangaUpscaler.upscaleToBitmap(
                        context = applicationContext,
                        inputBytes = wtBytes,
                        model = UpscalerModel.HOSHI_RESUNET_2X,
                        cacheKey = "bench_autoroute_${System.nanoTime()}",
                        priority = UpscalePriority.VISIBLE,
                    )
                    val dt = (System.nanoTime() - t0) / 1_000_000L
                    logLine("Auto-route COLOR webtoon via HOSHI_RESUNET_2X -> ILLUSTRATIONJANAI_V3_2X: ok=${routed != null} (${dt}ms)")
                    routed?.recycle()
                }

                // Copy compiled AOT v81 context binaries to external upscaler_bench/aot/ for easy adb pull
                val aotOut = File(benchDir, "aot").apply { mkdirs() }
                File(filesDir, "upscaler").listFiles()?.forEach { f ->
                    if (f.name.contains("_ctx")) {
                        f.copyTo(File(aotOut, f.name), overwrite = true)
                        logLine("Exported AOT artifact: ${f.name} (${f.length() / 1024} KB)")
                    }
                }

                logLine("BENCHMARK_DONE")
            } catch (e: Throwable) {
                Log.e(TAG, "Benchmark failed", e)
                logLine("BENCHMARK_ERROR: ${e.message}")
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
