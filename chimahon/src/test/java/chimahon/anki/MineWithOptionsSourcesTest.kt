package chimahon.anki

import android.content.ContextWrapper
import chimahon.LookupResult
import chimahon.TermResult
import hoshi.card.CardEnricher
import hoshi.card.CardEnrichment
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Test

class MineWithOptionsSourcesTest {

    @AfterEach
    fun tearDown() {
        AnkiCardCreator.resetBridgeFactoryForTests()
        AnkiCardCreator.resetFieldMapParserForTests()
        AnkiCardCreator.resetCardEnricherProviderForTests()
        AnkiCardCreator.resetRemoteImageFetcherForTests()
    }

    @Test
    fun `parseMassifSentences extracts highlighted ranges and decodes entities`() {
        val html = """
            <ul>
              <li class="text-japanese"><div>彼は<em>猫</em>が好き&amp;かわいい。</div></li>
              <li class="text-japanese"><div>&#x300C;<em>猫</em>&#x300D;が寝ている。</div></li>
              <li class="text-japanese"><div>ignored when over limit</div></li>
            </ul>
        """.trimIndent()

        val results = parseMassifSentences(html, limit = 2)

        assertEquals(2, results.size)
        assertEquals("彼は猫が好き&かわいい。", results[0].text)
        assertEquals(listOf(2 until 3), results[0].highlights)
        assertEquals("「猫」が寝ている。", results[1].text)
        assertEquals(listOf(1 until 2), results[1].highlights)
    }

    @Test
    fun `parseIusc parses valid candidates, drops invalid, and dedupes by fullUrl`() {
        val attrs = listOf(
            """{"turl":"https://t.bing.com/1","murl":"https://example.com/a.jpg","t":"Cat 1","purl":"https://example.com"}""",
            """{"turl":"https://t.bing.com/dup","murl":"https://example.com/a.jpg","t":"Duplicate"}""",
            """{"turl":"","murl":"https://example.com/missing-thumb.jpg"}""",
            """not json""",
            """{"turl":"https://t.bing.com/2","murl":"https://example.com/b.png","t":"Cat 2"}""",
        )

        val candidates = parseIusc(attrs)

        assertEquals(2, candidates.size)
        assertEquals("https://example.com/a.jpg", candidates[0].fullUrl)
        assertEquals("https://t.bing.com/1", candidates[0].thumbUrl)
        assertEquals("Cat 1", candidates[0].title)
        assertEquals("https://example.com/b.png", candidates[1].fullUrl)
    }

    @Test
    fun `validateAnkiImageBytes accepts valid images and rejects non-images or oversize`() {
        val bytes = byteArrayOf(1, 2, 3, 4)

        val png = validateAnkiImageBytes("https://example.com/cat.png?w=200", "image/png", bytes)
        assertNotNull(png)
        assertTrue(png!!.startsWith("hoshi_img_") && png.endsWith(".png"))

        val fallbackExt = validateAnkiImageBytes("https://example.com/img", "image/jpeg; charset=binary", bytes)
        assertNotNull(fallbackExt)
        assertTrue(fallbackExt!!.endsWith(".jpg"))

        assertNull(validateAnkiImageBytes("https://example.com/page.html", "text/html", bytes))
        assertNull(validateAnkiImageBytes("https://example.com/empty.png", "image/png", byteArrayOf()))
        assertNull(validateAnkiImageBytes("https://example.com/big.png", "image/png", bytes, maxBytes = 2))
    }

    @Test
    fun `addToAnki attaches picked web image and example sentence on Hoshi card`() = runTest {
        val storedMedia = mutableListOf<Pair<String, ByteArray>>()
        var capturedFields: Map<String, String> = emptyMap()
        val bridge = object : AnkiCardBridge {
            override fun hasPermission(): Boolean = true
            override suspend fun ensureDefaultDeckName(): String = "Mining"
            override suspend fun ensureLapisModelName(): String = "Lapis"
            override suspend fun ensureHoshiModelName(): String = HoshiPreset.MODEL_NAME
            override suspend fun getDeckId(deckName: String): Long = 1L
            override suspend fun findNotes(expression: String, modelName: String?, deckId: Long?): List<Long> = emptyList()
            override suspend fun storeMedia(filename: String, data: ByteArray): String {
                storedMedia += filename to data
                return filename
            }
            override suspend fun storeDeduplicatedMedia(filename: String, data: ByteArray): String = storeMedia(filename, data)
            override suspend fun storeMedia(source: AnkiSentenceAudioSource): String = "audio.m4a"
            override suspend fun addNote(deckName: String, modelName: String, fields: Map<String, String>, tags: List<String>): Long {
                capturedFields = fields
                return 42L
            }
            override suspend fun updateNoteFields(noteId: Long, fields: Map<String, String>) {}
            override fun triggerSync() {}
        }

        AnkiCardCreator.bridgeFactory = { bridge }
        AnkiCardCreator.cardEnricherProvider = {
            CardEnricher { _, _, _, _ -> CardEnrichment.Empty }
        }
        val expectedBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        AnkiCardCreator.remoteImageFetcher = { url ->
            assertEquals("https://example.com/cat.png", url)
            PreparedAnkiMediaPayload("hoshi_img_cat.png", expectedBytes)
        }

        val lookup = LookupResult(
            matched = "猫",
            deinflected = "猫",
            process = emptyArray(),
            term = TermResult(
                expression = "猫",
                reading = "ねこ",
                rules = "",
                glossaries = emptyArray(),
                frequencies = emptyArray(),
                pitches = emptyArray(),
            ),
            preprocessorSteps = 0,
        )

        val testFiles = Files.createTempDirectory("mine-options-test").toFile()
        val testContext = object : ContextWrapper(null) {
            override fun getFilesDir(): File = testFiles
        }
        val result = AnkiCardCreator.addToAnki(
            context = testContext,
            result = lookup,
            deck = "Mining",
            model = HoshiPreset.MODEL_NAME,
            fieldMapJson = "{}",
            tags = HoshiPreset.DEFAULT_TAGS,
            dupCheck = false,
            dupScope = "collection",
            dupAction = "allow",
            sentence = "窓辺で猫が寝ている。",
            offset = -1,
            screenshotBytes = byteArrayOf(1, 2, 3), // webImageUrl must take precedence
            webImageUrl = "https://example.com/cat.png",
        )

        assertEquals(AnkiResult.Success(42L), result)
        assertEquals("<img src=\"hoshi_img_cat.png\">", capturedFields["Image"])
        assertEquals("窓辺で<b>猫</b>が寝ている。", capturedFields["SentenceFurigana"])
        assertEquals(listOf("hoshi_img_cat.png"), storedMedia.map { it.first })
    }

    @Test
    fun `addToAnki falls back to thumbnail URL when primary web image fails`() = runTest {
        val fetched = mutableListOf<String>()
        var capturedFields: Map<String, String> = emptyMap()
        val bridge = object : AnkiCardBridge {
            override fun hasPermission(): Boolean = true
            override suspend fun ensureDefaultDeckName(): String = "Mining"
            override suspend fun ensureLapisModelName(): String = "Lapis"
            override suspend fun ensureHoshiModelName(): String = HoshiPreset.MODEL_NAME
            override suspend fun getDeckId(deckName: String): Long = 1L
            override suspend fun findNotes(expression: String, modelName: String?, deckId: Long?): List<Long> = emptyList()
            override suspend fun storeMedia(filename: String, data: ByteArray): String = filename
            override suspend fun storeMedia(source: AnkiSentenceAudioSource): String = "audio.m4a"
            override suspend fun addNote(deckName: String, modelName: String, fields: Map<String, String>, tags: List<String>): Long {
                capturedFields = fields
                return 43L
            }
            override suspend fun updateNoteFields(noteId: Long, fields: Map<String, String>) {}
            override fun triggerSync() {}
        }

        AnkiCardCreator.bridgeFactory = { bridge }
        AnkiCardCreator.cardEnricherProvider = {
            CardEnricher { _, _, _, _ -> CardEnrichment.Empty }
        }
        AnkiCardCreator.remoteImageFetcher = { url ->
            fetched += url
            if (url == "https://blocked.example.com/cat.jpg") {
                null
            } else {
                PreparedAnkiMediaPayload("hoshi_img_thumb.jpg", byteArrayOf(1, 2, 3))
            }
        }

        val lookup = LookupResult(
            matched = "猫",
            deinflected = "猫",
            process = emptyArray(),
            term = TermResult(
                expression = "猫",
                reading = "ねこ",
                rules = "",
                glossaries = emptyArray(),
                frequencies = emptyArray(),
                pitches = emptyArray(),
            ),
            preprocessorSteps = 0,
        )
        val testFiles = Files.createTempDirectory("mine-options-fallback-test").toFile()
        val testContext = object : ContextWrapper(null) {
            override fun getFilesDir(): File = testFiles
        }

        val result = AnkiCardCreator.addToAnki(
            context = testContext,
            result = lookup,
            deck = "Mining",
            model = HoshiPreset.MODEL_NAME,
            fieldMapJson = "{}",
            tags = HoshiPreset.DEFAULT_TAGS,
            dupCheck = false,
            dupScope = "collection",
            dupAction = "allow",
            sentence = "猫",
            offset = -1,
            webImageUrl = "https://blocked.example.com/cat.jpg",
            webImageFallbackUrl = "https://tse1.mm.bing.net/th/id/thumb.jpg",
        )

        assertEquals(AnkiResult.Success(43L), result)
        assertEquals(
            listOf("https://blocked.example.com/cat.jpg", "https://tse1.mm.bing.net/th/id/thumb.jpg"),
            fetched,
        )
        assertEquals("<img src=\"hoshi_img_thumb.jpg\">", capturedFields["Image"])
    }
}
