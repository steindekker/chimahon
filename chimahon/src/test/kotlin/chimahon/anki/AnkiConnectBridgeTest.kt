package chimahon.anki

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import hoshi.card.notetype.HoshiNoteType
import hoshi.card.notetype.NoteTypeSpec
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.ByteOrder
import java.util.Base64

class AnkiConnectBridgeTest {

    private val json = Json { ignoreUnknownKeys = true }

    private data class RecordedCall(
        val url: String,
        val action: String,
        val version: Int,
        val params: JsonObject?,
    )

    private fun createBridge(
        configuredUrl: String = "",
        gatewayIp: String? = "203.0.113.1",
        hoshiSpec: NoteTypeSpec = NoteTypeSpec(
            name = HoshiNoteType.Name,
            fields = HoshiNoteType.Fields,
            cardName = HoshiNoteType.CardName,
            front = "{{Term}}",
            back = "{{Meaning}}",
            css = ".hoshi { color: white; }",
        ),
        lapisAssets: Map<String, String> = mapOf(
            "front.html" to "{{Expression}}",
            "back.html" to "{{MainDefinition}}",
            "styling.css" to ".lapis {}",
        ),
        handler: (url: String, action: String, params: JsonObject?) -> String,
    ): Pair<AnkiConnectBridge, MutableList<RecordedCall>> {
        val calls = mutableListOf<RecordedCall>()
        val transport = AnkiConnectTransport { url, body, _, _ ->
            val obj = json.parseToJsonElement(body).jsonObject
            val action = obj["action"]!!.jsonPrimitive.content
            val version = obj["version"]!!.jsonPrimitive.content.toInt()
            val params = obj["params"] as? JsonObject
            calls += RecordedCall(url, action, version, params)
            handler(url, action, params)
        }
        val bridge = AnkiConnectBridge(
            configuredUrl = configuredUrl,
            transport = transport,
            gatewayProvider = { gatewayIp },
            hoshiSpecProvider = { hoshiSpec },
            lapisAssetReader = { name -> lapisAssets.getValue(name) },
            useSharedEndpointCache = false,
        )
        return bridge to calls
    }

    private fun ok(result: String): String = """{"result":$result,"error":null}"""

    @Test
    fun `parses default gateway from proc net route in little endian order`() {
        // 017100CB in little-endian = 203.0.113.1 (RFC 5737 TEST-NET-3)
        // 020000C6 in little-endian = 198.0.0.2 (higher metric, should lose)
        val table = """
            Iface   Destination     Gateway         Flags   RefCnt  Use     Metric  Mask            MTU     Window  IRTT
            eth0    00000000        020000C6        0003    0       0       200     00000000        0       0       0
            eth0    007100CB        00000000        0001    0       0       0       00FFFFFF        0       0       0
            eth0    00000000        017100CB        0003    0       0       10      00000000        0       0       0
        """.trimIndent()

        val gateway = AnkiConnectBridge.parseDefaultGatewayFromProcNetRoute(table, ByteOrder.LITTLE_ENDIAN)
        assertEquals("203.0.113.1", gateway)
    }

    @Test
    fun `parses default gateway from proc net route in big endian order`() {
        val table = """
            Iface   Destination     Gateway         Flags   RefCnt  Use     Metric  Mask            MTU     Window  IRTT
            eth0    00000000        CB007101        0003    0       0       0       00000000        0       0       0
        """.trimIndent()

        val gateway = AnkiConnectBridge.parseDefaultGatewayFromProcNetRoute(table, ByteOrder.BIG_ENDIAN)
        assertEquals("203.0.113.1", gateway)
    }

    @Test
    fun `returns null when proc net route has no default gateway`() {
        val table = """
            Iface   Destination     Gateway         Flags   RefCnt  Use     Metric  Mask            MTU     Window  IRTT
            eth0    007100CB        00000000        0001    0       0       0       00FFFFFF        0       0       0
        """.trimIndent()

        assertNull(AnkiConnectBridge.parseDefaultGatewayFromProcNetRoute(table, ByteOrder.LITTLE_ENDIAN))
    }

    @Test
    fun `derives on-link subnet dot-1 gateway candidate when policy routing omits default route`() {
        // 007100CB (LE) = 203.0.113.0 (RFC 5737 TEST-NET-3), mask 00FFFFFF = /24 -> 203.0.113.1
        val table = """
            Iface   Destination     Gateway         Flags   RefCnt  Use     Metric  Mask            MTU     Window  IRTT
            lo      0000007F        00000000        0001    0       0       0       000000FF        0       0       0
            eth0    007100CB        00000000        0001    0       0       0       00FFFFFF        0       0       0
        """.trimIndent()

        assertEquals(
            listOf("203.0.113.1"),
            AnkiConnectBridge.parseGatewayCandidatesFromProcNetRoute(table, ByteOrder.LITTLE_ENDIAN),
        )
    }

    @Test
    fun `candidate endpoints prefer explicit url or probe localhost then gateway`() {
        assertEquals(
            listOf("http://example.invalid:9999"),
            AnkiConnectBridge.buildCandidateEndpoints("example.invalid:9999/") { "203.0.113.1" },
        )
        assertEquals(
            listOf("https://anki.example.invalid"),
            AnkiConnectBridge.buildCandidateEndpoints("https://anki.example.invalid/") { "203.0.113.1" },
        )
        assertEquals(
            listOf("http://127.0.0.1:8765", "http://203.0.113.1:8765"),
            AnkiConnectBridge.buildCandidateEndpoints("") { "203.0.113.1" },
        )
        assertEquals(
            listOf("http://127.0.0.1:8765"),
            AnkiConnectBridge.buildCandidateEndpoints("") { "127.0.0.1" },
        )
    }

    @Test
    fun `auto-probes gateway when localhost is unreachable and caches resolved endpoint`() = runTest {
        val (bridge, calls) = createBridge(configuredUrl = "", gatewayIp = "203.0.113.1") { url, action, _ ->
            if (url == "http://127.0.0.1:8765") throw IOException("Connection refused")
            when (action) {
                "version" -> ok("6")
                "deckNames" -> ok("""["Default","Chimahon"]""")
                else -> error("Unexpected action $action")
            }
        }

        assertTrue(bridge.isAvailable())
        assertEquals("http://203.0.113.1:8765", bridge.resolvedEndpoint())

        val decks = bridge.deckNames()
        assertEquals(listOf("Default", "Chimahon"), decks)

        // Second call reused cached gateway without re-probing localhost.
        val deckCall = calls.last()
        assertEquals("http://203.0.113.1:8765", deckCall.url)
        assertEquals("deckNames", deckCall.action)
        assertEquals(6, deckCall.version)
        assertEquals(1, calls.count { it.url == "http://127.0.0.1:8765" })
    }

    @Test
    fun `ensureHoshiModelName creates Hoshi note type matching hoshi-card spec when absent`() = runTest {
        val existingModels = mutableListOf("Basic")
        val (bridge, calls) = createBridge(configuredUrl = "http://127.0.0.1:8765") { _, action, params ->
            when (action) {
                "version" -> ok("6")
                "modelNames" -> ok(buildJsonArray { existingModels.forEach { add(JsonPrimitive(it)) } }.toString())
                "createModel" -> {
                    existingModels += params!!["modelName"]!!.jsonPrimitive.content
                    ok("{}")
                }
                else -> error("Unexpected action $action")
            }
        }

        assertEquals(HoshiNoteType.Name, bridge.ensureHoshiModelName())
        val createCall = calls.single { it.action == "createModel" }
        val params = createCall.params!!
        assertEquals(HoshiNoteType.Name, params["modelName"]!!.jsonPrimitive.content)
        assertEquals(
            HoshiNoteType.Fields,
            params["inOrderFields"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(".hoshi { color: white; }", params["css"]!!.jsonPrimitive.content)
        assertEquals(false, params["isCloze"]!!.jsonPrimitive.booleanOrNull)
        val template = params["cardTemplates"]!!.jsonArray.single().jsonObject
        assertEquals(HoshiNoteType.CardName, template["Name"]!!.jsonPrimitive.content)
        assertEquals("{{Term}}", template["Front"]!!.jsonPrimitive.content)
        assertEquals("{{Meaning}}", template["Back"]!!.jsonPrimitive.content)

        // Second call must be a no-op since Hoshi already exists.
        assertEquals(HoshiNoteType.Name, bridge.ensureHoshiModelName())
        assertEquals(1, calls.count { it.action == "createModel" })
    }

    @Test
    fun `ensureLapisModelName creates Lapis note type when absent`() = runTest {
        val (bridge, calls) = createBridge(configuredUrl = "http://127.0.0.1:8765") { _, action, _ ->
            when (action) {
                "version" -> ok("6")
                "modelNames" -> ok("""["Basic"]""")
                "createModel" -> ok("{}")
                else -> error("Unexpected action $action")
            }
        }

        assertEquals(LapisPreset.MODEL_NAME, bridge.ensureLapisModelName())
        val params = calls.single { it.action == "createModel" }.params!!
        assertEquals(LapisPreset.MODEL_NAME, params["modelName"]!!.jsonPrimitive.content)
        assertEquals(
            LapisPreset.fields,
            params["inOrderFields"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        val template = params["cardTemplates"]!!.jsonArray.single().jsonObject
        assertEquals("Card 1", template["Name"]!!.jsonPrimitive.content)
        assertEquals("{{Expression}}", template["Front"]!!.jsonPrimitive.content)
        assertEquals("{{MainDefinition}}", template["Back"]!!.jsonPrimitive.content)
    }

    @Test
    fun `findNotes scopes to deck via getDeckId and filters to exact sort-field matches`() = runTest {
        val (bridge, calls) = createBridge(configuredUrl = "http://127.0.0.1:8765") { _, action, _ ->
            when (action) {
                "version" -> ok("6")
                "deckNamesAndIds" -> ok("""{"Default":1,"Japanese::Mining":42}""")
                "findNotes" -> ok("[101, 202, 303]")
                "notesInfo" -> ok(
                    buildJsonArray {
                        // Exact match in sort field (order 0)
                        add(
                            buildJsonObject {
                                put("noteId", 101L)
                                put(
                                    "fields",
                                    buildJsonObject {
                                        put("Term", buildJsonObject { put("value", "<b>食べる</b>"); put("order", 0) })
                                        put("Sentence", buildJsonObject { put("value", "りんごを食べる"); put("order", 1) })
                                    },
                                )
                            },
                        )
                        // False positive: expression only appears in Sentence, not sort field
                        add(
                            buildJsonObject {
                                put("noteId", 202L)
                                put(
                                    "fields",
                                    buildJsonObject {
                                        put("Term", buildJsonObject { put("value", "林檎"); put("order", 0) })
                                        put("Sentence", buildJsonObject { put("value", "林檎を食べる"); put("order", 1) })
                                    },
                                )
                            },
                        )
                        // Exact match with HTML entity & whitespace
                        add(
                            buildJsonObject {
                                put("noteId", 303L)
                                put(
                                    "fields",
                                    buildJsonObject {
                                        put("Expression", buildJsonObject { put("value", " 食べる&nbsp;"); put("order", 0) })
                                    },
                                )
                            },
                        )
                    }.toString(),
                )
                else -> error("Unexpected action $action")
            }
        }

        val deckId = bridge.getDeckId("Japanese::Mining")
        assertEquals(42L, deckId)

        val matched = bridge.findNotes("食べる", modelName = "Hoshi", deckId = deckId)
        assertEquals(listOf(101L, 303L), matched)

        val findCall = calls.single { it.action == "findNotes" }
        assertEquals("""deck:"Japanese::Mining" note:"Hoshi" "食べる"""", findCall.params!!["query"]!!.jsonPrimitive.content)
    }

    @Test
    fun `addNote orders fields from modelFieldNames, allows duplicates, and returns note ID`() = runTest {
        val (bridge, calls) = createBridge(configuredUrl = "http://127.0.0.1:8765") { _, action, _ ->
            when (action) {
                "version" -> ok("6")
                "modelFieldNames" -> ok("""["Term","Reading","Meaning"]""")
                "addNote" -> ok("987654321")
                else -> error("Unexpected action $action")
            }
        }

        val noteId = bridge.addNote(
            deckName = "Chimahon",
            modelName = "Hoshi",
            fields = mapOf("Term" to "星", "Meaning" to "star", "IgnoredField" to "nope"),
            tags = listOf("hoshi", "hoshi", "manga"),
        )

        assertEquals(987654321L, noteId)
        val note = calls.single { it.action == "addNote" }.params!!["note"]!!.jsonObject
        assertEquals("Chimahon", note["deckName"]!!.jsonPrimitive.content)
        assertEquals("Hoshi", note["modelName"]!!.jsonPrimitive.content)
        val fields = note["fields"]!!.jsonObject
        assertEquals(listOf("Term", "Reading", "Meaning"), fields.keys.toList())
        assertEquals("星", fields["Term"]!!.jsonPrimitive.content)
        assertEquals("", fields["Reading"]!!.jsonPrimitive.content)
        assertEquals("star", fields["Meaning"]!!.jsonPrimitive.content)
        assertTrue(note["options"]!!.jsonObject["allowDuplicate"]!!.jsonPrimitive.booleanOrNull == true)
        assertEquals(listOf("hoshi", "manga"), note["tags"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `updateNoteFields sends partial field updates`() = runTest {
        val (bridge, calls) = createBridge(configuredUrl = "http://127.0.0.1:8765") { _, action, _ ->
            when (action) {
                "version" -> ok("6")
                "updateNoteFields" -> ok("null")
                else -> error("Unexpected action $action")
            }
        }

        bridge.updateNoteFields(555L, mapOf("Image" to """<img src="shot.webp">"""))
        val note = calls.single { it.action == "updateNoteFields" }.params!!["note"]!!.jsonObject
        assertEquals(555L, note["id"]!!.jsonPrimitive.longOrNull)
        assertEquals("""<img src="shot.webp">""", note["fields"]!!.jsonObject["Image"]!!.jsonPrimitive.content)
    }

    @Test
    fun `storeMedia and storeDeduplicatedMedia encode base64 and skip existing files`() = runTest {
        val storedFiles = mutableSetOf("existing_cover.webp")
        val payload = byteArrayOf(1, 2, 3, 4)
        val (bridge, calls) = createBridge(configuredUrl = "http://127.0.0.1:8765") { _, action, params ->
            when (action) {
                "version" -> ok("6")
                "getMediaFilesNames" -> {
                    val pattern = params!!["pattern"]!!.jsonPrimitive.content
                    val matches = storedFiles.filter { it == pattern }
                    ok(buildJsonArray { matches.forEach { add(JsonPrimitive(it)) } }.toString())
                }
                "storeMediaFile" -> {
                    val name = params!!["filename"]!!.jsonPrimitive.content
                    storedFiles += name
                    ok("\"$name\"")
                }
                else -> error("Unexpected action $action")
            }
        }

        assertEquals("existing_cover.webp", bridge.storeDeduplicatedMedia("existing_cover.webp", payload))
        assertEquals(0, calls.count { it.action == "storeMediaFile" })

        val stored = bridge.storeMedia("new_shot.webp", payload)
        assertEquals("new_shot.webp", stored)
        val upload = calls.single { it.action == "storeMediaFile" }.params!!
        assertEquals(Base64.getEncoder().encodeToString(payload), upload["data"]!!.jsonPrimitive.content)
    }

    @Test
    fun `guiBrowseSuspend and sync call AnkiConnect actions and propagate RPC errors`() = runTest {
        val (bridge, calls) = createBridge(configuredUrl = "http://127.0.0.1:8765") { _, action, _ ->
            when (action) {
                "version" -> ok("6")
                "guiBrowse" -> ok("[11, 22]")
                "sync" -> ok("null")
                "createDeck" -> """{"result":null,"error":"collection is locked"}"""
                else -> error("Unexpected action $action")
            }
        }

        assertEquals(listOf(11L, 22L), bridge.guiBrowseSuspend("nid:11 or nid:22"))
        bridge.sync()
        assertEquals(1, calls.count { it.action == "sync" })

        val err = assertThrows(AnkiConnectException::class.java) {
            kotlinx.coroutines.runBlocking { bridge.ensureDefaultDeckName() }
        }
        assertTrue(err.message!!.contains("collection is locked"))
    }

    @Test
    fun `AnkiBridgeFactory chooses AnkiDroid when installed and AnkiConnect when selected or absent`() {
        val contextInstalled = mockk<Context>()
        val pmInstalled = mockk<PackageManager>()
        val providerInfo = ProviderInfo().apply { packageName = "com.ichi2.anki" }
        every { contextInstalled.packageManager } returns pmInstalled
        every { pmInstalled.getPackageInfo("com.ichi2.anki", 0) } returns PackageInfo()
        every { pmInstalled.resolveContentProvider("com.ichi2.anki.flashcards", 0) } returns providerInfo

        assertTrue(AnkiBridgeFactory.create(contextInstalled, "com.ichi2.anki", "") is AnkiDroidBridge)
        assertFalse(AnkiBridgeFactory.isUsingAnkiConnect(contextInstalled, "com.ichi2.anki"))
        assertTrue(
            AnkiBridgeFactory.create(contextInstalled, AnkiAppSelection.ANKI_CONNECT_PACKAGE, "") is AnkiConnectBridge,
        )
        assertTrue(AnkiBridgeFactory.isUsingAnkiConnect(contextInstalled, AnkiAppSelection.ANKI_CONNECT_PACKAGE))

        val contextAbsent = mockk<Context>()
        val pmAbsent = mockk<PackageManager>()
        every { contextAbsent.packageManager } returns pmAbsent
        every { pmAbsent.getPackageInfo("com.ichi2.anki", 0) } throws PackageManager.NameNotFoundException()

        assertTrue(AnkiBridgeFactory.create(contextAbsent, "com.ichi2.anki", "") is AnkiConnectBridge)
        assertTrue(AnkiBridgeFactory.isUsingAnkiConnect(contextAbsent, "com.ichi2.anki"))
    }
}
