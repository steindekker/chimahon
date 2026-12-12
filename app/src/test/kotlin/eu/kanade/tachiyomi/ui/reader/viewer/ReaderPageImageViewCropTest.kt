package eu.kanade.tachiyomi.ui.reader.viewer

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ReaderPageImageViewCropTest {

    @Test
    fun `full normalized rect returns null without cropping`() {
        assertNull(
            ReaderPageImageView.computeCropPixelBounds(
                width = 2000,
                height = 3000,
                normLeft = 0f,
                normTop = 0f,
                normRight = 1f,
                normBottom = 1f,
            ),
        )
    }

    @Test
    fun `scales normalized crop rect to 2x upscaled bitmap dimensions`() {
        // Original 1000x1500 with 50px horizontal and 75px vertical borders ->
        // normalized [0.05, 0.05, 0.95, 0.95]. On a 2x upscaled 2000x3000 bitmap:
        // left=100, top=150, cropW=1800, cropH=2700.
        val bounds = ReaderPageImageView.computeCropPixelBounds(
            width = 2000,
            height = 3000,
            normLeft = 0.05f,
            normTop = 0.05f,
            normRight = 0.95f,
            normBottom = 0.95f,
        )
        assertArrayEquals(intArrayOf(100, 150, 1800, 2700), bounds)
    }

    @Test
    fun `invalid dimensions or non-finite coordinates return null`() {
        assertNull(ReaderPageImageView.computeCropPixelBounds(0, 100, 0.1f, 0.1f, 0.9f, 0.9f))
        assertNull(ReaderPageImageView.computeCropPixelBounds(100, -1, 0.1f, 0.1f, 0.9f, 0.9f))
        assertNull(ReaderPageImageView.computeCropPixelBounds(100, 100, Float.NaN, 0f, 1f, 1f))
        assertNull(ReaderPageImageView.computeCropPixelBounds(100, 100, 0f, 0f, Float.POSITIVE_INFINITY, 1f))
    }

    @Test
    fun `clamps out-of-range and degenerate coordinates to valid positive pixel bounds`() {
        val bounds = ReaderPageImageView.computeCropPixelBounds(
            width = 1000,
            height = 1000,
            normLeft = 0.5f,
            normTop = 0.5f,
            normRight = 0.5f,
            normBottom = 0.4f,
        )
        assertArrayEquals(intArrayOf(500, 500, 1, 1), bounds)
    }
}
