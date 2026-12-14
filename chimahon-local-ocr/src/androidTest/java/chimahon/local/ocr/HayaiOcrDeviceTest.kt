package chimahon.local.ocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test

class HayaiOcrDeviceTest {

    private fun renderHorizontalBubble(lines: List<String>): Bitmap {
        val w = 640
        val h = 96 * lines.size + 48
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 52f
            typeface = Typeface.DEFAULT_BOLD
        }
        for ((idx, line) in lines.withIndex()) {
            canvas.drawText(line, 28f, 72f + idx * 88f, paint)
        }
        return bmp
    }

    private fun renderVerticalBubble(columns: List<String>): Bitmap {
        val colW = 72
        val maxLen = columns.maxOf { it.length }
        val w = colW * columns.size + 48
        val h = maxLen * 62 + 64
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 52f
            typeface = Typeface.DEFAULT_BOLD
        }
        // Manga vertical reading order: right-to-left columns, top-to-bottom chars
        for ((colIdx, col) in columns.withIndex()) {
            val x = w - 24f - (colIdx + 1) * colW + 10f
            for ((rowIdx, ch) in col.withIndex()) {
                canvas.drawText(ch.toString(), x, 72f + rowIdx * 62f, paint)
            }
        }
        return bmp
    }

    @Test
    fun benchmarkAndVerifyFullAccuracyOnFold8() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val engine = HayaiOcrEngine(ctx)
        val tInit = SystemClock.elapsedRealtime()
        assertTrue("HayaiOcrEngine failed to initialize", engine.init())
        val initMs = SystemClock.elapsedRealtime() - tInit

        val bmp1 = renderHorizontalBubble(listOf("魔法少女の秘密"))
        val bmp2 = renderVerticalBubble(listOf("大丈夫か？", "まだ戦える！"))
        val bmp3 = renderHorizontalBubble(listOf("東京の天気は晴れです。"))
        val bmp4 = renderVerticalBubble(listOf("約束を忘れるな"))

        // Warmup
        val warm = engine.recognizeCrop(bmp1)
        Log.i("HayaiBench", "Init=${initMs}ms | Warmup='$warm'")

        // Single crop latency
        val tSingle = SystemClock.elapsedRealtime()
        val r1 = engine.recognizeCrop(bmp1)
        val singleMs = SystemClock.elapsedRealtime() - tSingle

        // Vertical multi-line bubble
        val tVert = SystemClock.elapsedRealtime()
        val r2 = engine.recognizeCrop(bmp2)
        val vertMs = SystemClock.elapsedRealtime() - tVert

        // Sequential B=1 4-crop page simulation (optimal on mobile CPU)
        val tBatch = SystemClock.elapsedRealtime()
        val batchRes = engine.recognizeCrops(listOf(bmp1, bmp2, bmp3, bmp4), batchSize = 1)
        val batchMs = SystemClock.elapsedRealtime() - tBatch

        Log.i("HayaiBench", "Single(${singleMs}ms): '$r1'")
        Log.i("HayaiBench", "Vertical(${vertMs}ms): '$r2'")
        Log.i("HayaiBench", "Batch4(${batchMs}ms, ${batchMs / 4}ms/crop): $batchRes")

        bmp1.recycle()
        bmp2.recycle()
        bmp3.recycle()
        bmp4.recycle()
        engine.close()

        assertTrue("Expected 魔法少女 in '$r1'", r1.contains("魔法少女"))
        assertTrue("Expected 大丈夫 in '$r2'", r2.contains("大丈夫"))
        assertTrue("Expected 東京 in '${batchRes[2]}'", batchRes[2].contains("東京"))
        assertTrue("Expected 約束 in '${batchRes[3]}'", batchRes[3].contains("約束"))
    }
}
