package chimahon.upscaler

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class QnnUpscalerTest {
    @Test
    fun `buildShiftedTileStarts covers exact and non-multiple dimensions without overhang`() {
        // Smaller than single tile -> single tile at 0
        assertArrayEquals(intArrayOf(0), QnnUpscaler.buildShiftedTileStarts(length = 240, tile = 352))
        // Exact single tile
        assertArrayEquals(intArrayOf(0), QnnUpscaler.buildShiftedTileStarts(length = 352, tile = 352))
        // 840px width with 352px tiles -> 3 tiles: 0, 352, shifted 488 (488+352=840)
        assertArrayEquals(intArrayOf(0, 352, 488), QnnUpscaler.buildShiftedTileStarts(length = 840, tile = 352))
        // 1200px height with 352px tiles -> 4 tiles: 0, 352, 704, shifted 848 (848+352=1200)
        assertArrayEquals(intArrayOf(0, 352, 704, 848), QnnUpscaler.buildShiftedTileStarts(length = 1200, tile = 352))
        // Unfolded dual-page spread 1920px width -> 6 tiles ending at 1568 (1568+352=1920)
        val spreadStarts = QnnUpscaler.buildShiftedTileStarts(length = 1920, tile = 352)
        assertEquals(6, spreadStarts.size)
        assertEquals(1920 - 352, spreadStarts.last())
    }

    @Test
    fun `all active upscaler models have valid metadata`() {
        for (model in UpscalerModel.entries) {
            if (model == UpscalerModel.OFF) {
                assertEquals(1, model.scale)
                continue
            }
            assertEquals(2, model.scale, "Expected 2x scale for ${model.name}")
            assertTrue(model.tileSize >= 256, "Tile size too small for ${model.name}")
            if (model.usesQnnNpu) {
                assertTrue(model.qnnModelCandidates.isNotEmpty(), "Missing QNN candidates for ${model.name}")
                assertTrue(model.qnnContextFilename.endsWith("_ctx.onnx"), "Bad context filename for ${model.name}")
            } else {
                assertTrue(model.paramAsset.endsWith(".param"), "Missing ncnn param for ${model.name}")
                assertTrue(model.binAsset.endsWith(".bin"), "Missing ncnn bin for ${model.name}")
            }
        }
    }
}
