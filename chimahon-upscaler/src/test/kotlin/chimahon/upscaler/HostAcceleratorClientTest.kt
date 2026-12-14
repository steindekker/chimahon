package chimahon.upscaler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class HostAcceleratorClientTest {
    @Test
    fun `parseDefaultGatewayFromProcRoute parses little-endian hex default gateway`() {
        // 192.0.2.1 (RFC 5737 TEST-NET-1) in little-endian hex: 01 02 00 C0 -> 010200C0
        val sampleRoute = """
            Iface	Destination	Gateway	Flags	RefCnt	Use	Metric	Mask	MTU	Window	IRTT
            eth0	00000000	010200C0	0003	0	0	0	00000000	0	0	0
            eth0	000200C0	00000000	0001	0	0	0	00FFFFFF	0	0	0
        """.trimIndent()

        assertEquals("192.0.2.1", HostAcceleratorClient.parseDefaultGatewayFromProcRoute(sampleRoute))
    }

    @Test
    fun `parseDefaultGatewayFromProcRoute derives subnet dot-1 gateway when policy routing omits default row`() {
        // Policy-routed Android/container /proc/net/route often has only the on-link subnet row:
        // 000200C0 (LE) = 192.0.2.0 (RFC 5737 TEST-NET-1), mask 00FFFFFF = 255.255.255.0 -> 192.0.2.1
        val sampleRoute = """
            Iface	Destination	Gateway	Flags	RefCnt	Use	Metric	Mask	MTU	Window	IRTT
            eth0	000200C0	00000000	0001	0	0	0	00FFFFFF	0	0	0
        """.trimIndent()

        assertEquals(
            "192.0.2.1",
            HostAcceleratorClient.parseDefaultGatewayFromProcRoute(sampleRoute, ByteOrder.LITTLE_ENDIAN),
        )
    }

    @Test
    fun `parseDefaultGatewayFromProcRoute returns null when only loopback route exists`() {
        val sampleRoute = """
            Iface	Destination	Gateway	Flags	RefCnt	Use	Metric	Mask
            lo	0000007F	00000000	0001	0	0	0	000000FF
        """.trimIndent()

        assertNull(HostAcceleratorClient.parseDefaultGatewayFromProcRoute(sampleRoute, ByteOrder.LITTLE_ENDIAN))
    }

    @Test
    fun `encodeCropBatch frames count and lengths in little-endian`() {
        val c1 = byteArrayOf(1, 2, 3)
        val c2 = byteArrayOf(4, 5)
        val framed = HostAcceleratorClient.encodeCropBatch(listOf(c1, c2))

        val buf = ByteBuffer.wrap(framed).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(2, buf.int)
        assertEquals(3, buf.int)
        val out1 = ByteArray(3).also { buf.get(it) }
        assertEquals(c1.toList(), out1.toList())
        assertEquals(2, buf.int)
        val out2 = ByteArray(2).also { buf.get(it) }
        assertEquals(c2.toList(), out2.toList())
        assertEquals(0, buf.remaining())
    }

    @Test
    fun `shouldSkipLocalFallbackForHostBwOnly skips slow local fallback for color pages on HOSHI_RESUNET_2X-only host`() {
        assertTrue(
            MangaUpscaler.shouldSkipLocalFallbackForHostBwOnly(
                requestedModel = UpscalerModel.HOSHI_RESUNET_2X,
                hostAvailableForUpscale = true,
                hostSupportsColorFallback = false,
                colorClass = PageColorClass.COLOR,
            ),
        )
        assertTrue(
            MangaUpscaler.shouldSkipLocalFallbackForHostBwOnly(
                requestedModel = UpscalerModel.HOSHI_RESUNET_2X,
                hostAvailableForUpscale = true,
                hostSupportsColorFallback = false,
                colorClass = null,
            ),
        )
    }

    @Test
    fun `shouldSkipLocalFallbackForHostBwOnly preserves mobile fallback and B&W or color-capable hosts`() {
        // Mobile (Fold 8): host accelerator is unavailable -> never skip local NPU/Vulkan routing
        assertFalse(
            MangaUpscaler.shouldSkipLocalFallbackForHostBwOnly(
                requestedModel = UpscalerModel.HOSHI_RESUNET_2X,
                hostAvailableForUpscale = false,
                hostSupportsColorFallback = false,
                colorClass = PageColorClass.COLOR,
            ),
        )
        // Host advertises REALESRGAN_ANIME_2X color model -> do not skip
        assertFalse(
            MangaUpscaler.shouldSkipLocalFallbackForHostBwOnly(
                requestedModel = UpscalerModel.HOSHI_RESUNET_2X,
                hostAvailableForUpscale = true,
                hostSupportsColorFallback = true,
                colorClass = PageColorClass.COLOR,
            ),
        )
        // B&W and tinted pages are handled by HOSHI_RESUNET_2X
        assertFalse(
            MangaUpscaler.shouldSkipLocalFallbackForHostBwOnly(
                requestedModel = UpscalerModel.HOSHI_RESUNET_2X,
                hostAvailableForUpscale = true,
                hostSupportsColorFallback = false,
                colorClass = PageColorClass.BW,
            ),
        )
        assertFalse(
            MangaUpscaler.shouldSkipLocalFallbackForHostBwOnly(
                requestedModel = UpscalerModel.HOSHI_RESUNET_2X,
                hostAvailableForUpscale = true,
                hostSupportsColorFallback = false,
                colorClass = PageColorClass.TINTED,
            ),
        )
        // Non-bwOnly model -> do not skip
        assertFalse(
            MangaUpscaler.shouldSkipLocalFallbackForHostBwOnly(
                requestedModel = UpscalerModel.REALESRGAN_ANIME_2X,
                hostAvailableForUpscale = true,
                hostSupportsColorFallback = false,
                colorClass = PageColorClass.COLOR,
            ),
        )
    }
}
