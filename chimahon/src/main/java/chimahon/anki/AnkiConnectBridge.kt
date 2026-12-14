package chimahon.anki

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import hoshi.card.notetype.HoshiNoteType
import hoshi.card.notetype.NoteTypeSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class AnkiConnectException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

fun interface AnkiConnectTransport {
    fun post(url: String, body: String, connectTimeoutMs: Int, readTimeoutMs: Int): String
}

class HttpAnkiConnectTransport : AnkiConnectTransport {
    override fun post(url: String, body: String, connectTimeoutMs: Int, readTimeoutMs: Int): String {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            instanceFollowRedirects = false
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            doOutput = true
            setFixedLengthStreamingMode(bytes.size)
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        return try {
            conn.outputStream.use { out ->
                out.write(bytes)
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) {
                conn.inputStream
            } else {
                conn.errorStream ?: throw IOException("AnkiConnect HTTP $code")
            }
            val text = stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            if (code !in 200..299) {
                throw IOException("AnkiConnect HTTP $code: ${text.take(200)}")
            }
            text
        } finally {
            conn.disconnect()
        }
    }
}

/**
 * [AnkiCardBridge] implementation backed by Desktop Anki's AnkiConnect JSON-RPC v6 API.
 *
 * When [configuredUrl] is blank, probes `http://127.0.0.1:8765` and the default network
 * gateway (`http://<gateway>:8765`, discovered dynamically from `/proc/net/route`), which
 * automatically connects to a Linux/macOS/Windows host running Anki from Waydroid or an
 * Android emulator without hardcoding any private IP.
 */
class AnkiConnectBridge(
    private val context: Context? = null,
    private val configuredUrl: String = AnkiAppSelection.ankiConnectUrl,
    private val transport: AnkiConnectTransport = HttpAnkiConnectTransport(),
    private val gatewayProvider: () -> String? = { detectDefaultGatewayIp(context) },
    private val gatewayCandidatesProvider: (() -> List<String>)? = null,
    private val hoshiSpecProvider: () -> NoteTypeSpec = {
        val ctx = requireNotNull(context) { "Context required to load Hoshi note type assets" }
        HoshiNoteType.spec(ctx)
    },
    private val lapisAssetReader: (String) -> String = { filename ->
        val ctx = requireNotNull(context) { "Context required to load Lapis note type assets" }
        ctx.assets.open("lapis/$filename").use { input ->
            input.bufferedReader(StandardCharsets.UTF_8).readText()
        }
    },
    private val probeTimeoutMs: Int = DEFAULT_PROBE_TIMEOUT_MS,
    private val requestTimeoutMs: Int = DEFAULT_REQUEST_TIMEOUT_MS,
    private val mediaTimeoutMs: Int = DEFAULT_MEDIA_TIMEOUT_MS,
    private val backgroundScope: CoroutineScope = defaultBackgroundScope,
    private val useSharedEndpointCache: Boolean = true,
) : AnkiCardBridge {

    private val normalizedConfiguredUrl = configuredUrl.trim()
    private val localEndpointCache = ConcurrentHashMap<String, String>()
    private val deckNameById = ConcurrentHashMap<Long, String>()

    companion object {
        private const val TAG = "AnkiConnectBridge"
        const val DEFAULT_PORT = 8765
        const val LOCALHOST_URL = "http://127.0.0.1:$DEFAULT_PORT"
        private const val ANKI_CONNECT_VERSION = 6
        private const val DEFAULT_PROBE_TIMEOUT_MS = 1_500
        private const val DEFAULT_REQUEST_TIMEOUT_MS = 10_000
        private const val DEFAULT_MEDIA_TIMEOUT_MS = 30_000
        private const val NOTES_INFO_CHUNK_SIZE = 250
        private const val SYNC_COOLDOWN_NS = 120_000_000_000L

        private val json = Json { ignoreUnknownKeys = true }
        private val sharedResolvedEndpoints = ConcurrentHashMap<String, String>()
        private val sharedDeckNameById = ConcurrentHashMap<Long, String>()
        private val lastSyncTimeNs = AtomicLong(0L)
        private val defaultBackgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private val STYLE_PATTERN = Regex("(?is)<style.*?>.*?</style>")
        private val SCRIPT_PATTERN = Regex("(?is)<script.*?>.*?</script>")
        private val IMG_PATTERN = Regex("(?i)<img\\s+[^>]*src=[\"']?([^\"'>\\s]+)[\"']?[^>]*>")
        private val TAG_PATTERN = Regex("<[^>]*>")
        private val NUMERIC_ENTITY_PATTERN = Regex("&#(x?[0-9a-fA-F]+);")

        fun clearEndpointCache() {
            sharedResolvedEndpoints.clear()
            sharedDeckNameById.clear()
        }

        fun cachedResolvedEndpoint(configuredUrl: String = AnkiAppSelection.ankiConnectUrl): String? =
            sharedResolvedEndpoints[configuredUrl.trim()]

        internal fun normalizeAnkiConnectUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            val withScheme = if (
                trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "http://$trimmed"
            }
            return withScheme.trimEnd('/')
        }

        internal fun buildCandidateEndpoints(
            configuredUrl: String,
            gatewayProvider: () -> String? = { detectDefaultGatewayIp(null) },
        ): List<String> = buildCandidateEndpointsFromGateways(
            configuredUrl = configuredUrl,
            gateways = listOfNotNull(gatewayProvider()),
        )

        internal fun buildCandidateEndpointsFromGateways(
            configuredUrl: String,
            gateways: List<String>,
        ): List<String> {
            val explicit = normalizeAnkiConnectUrl(configuredUrl)
            if (explicit.isNotEmpty()) return listOf(explicit)

            val candidates = linkedSetOf(LOCALHOST_URL)
            for (rawGw in gateways) {
                val gateway = rawGw.trim().takeIf { it.isNotEmpty() && it != "127.0.0.1" && it != "0.0.0.0" }
                if (gateway != null) {
                    candidates += "http://$gateway:$DEFAULT_PORT"
                }
            }
            return candidates.toList()
        }

        internal fun detectDefaultGatewayIp(context: Context? = null): String? =
            detectGatewayCandidateIps(context).firstOrNull()

        internal fun detectGatewayCandidateIps(context: Context? = null): List<String> {
            val candidates = LinkedHashSet<String>()
            if (context != null) {
                candidates += detectGatewaysFromConnectivityManager(context)
            }
            runCatching {
                val routeFile = File("/proc/net/route")
                if (routeFile.isFile && routeFile.canRead()) {
                    candidates += parseGatewayCandidatesFromProcNetRoute(routeFile.readText(StandardCharsets.UTF_8))
                }
            }
            return candidates.toList()
        }

        private fun detectGatewaysFromConnectivityManager(context: Context): List<String> = runCatching {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching emptyList()
            val network = cm.activeNetwork ?: return@runCatching emptyList()
            val lp = cm.getLinkProperties(network) ?: return@runCatching emptyList()
            val ips = LinkedHashSet<String>()

            // 1. Default route IPv4 gateway (works under Android policy routing where /proc/net/route
            //    only exposes the main table and omits per-interface tables like table eth0).
            for (route in lp.routes) {
                val gw = route.gateway
                if (route.isDefaultRoute && gw is Inet4Address && !gw.isAnyLocalAddress && !gw.isLoopbackAddress) {
                    gw.hostAddress?.let { ips.add(it) }
                }
            }
            // 2. DHCP server address (API 30+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val dhcp = lp.dhcpServerAddress
                if (dhcp is Inet4Address && !dhcp.isAnyLocalAddress && !dhcp.isLoopbackAddress) {
                    dhcp.hostAddress?.let { ips.add(it) }
                }
            }
            // 3. Non-loopback IPv4 DNS servers
            for (dns in lp.dnsServers) {
                if (dns is Inet4Address && !dns.isAnyLocalAddress && !dns.isLoopbackAddress) {
                    dns.hostAddress?.let { ips.add(it) }
                }
            }
            ips.toList()
        }.getOrDefault(emptyList())

        internal fun parseDefaultGatewayFromProcNetRoute(
            routeTable: String,
            byteOrder: ByteOrder = ByteOrder.nativeOrder(),
        ): String? {
            data class RouteCandidate(val metric: Int, val gatewayIp: String)

            val candidates = routeTable.lineSequence()
                .drop(1)
                .mapNotNull { line ->
                    val cols = line.trim().split(Regex("\\s+"))
                    if (cols.size < 8) return@mapNotNull null
                    val destination = cols[1]
                    val gatewayHex = cols[2]
                    val flags = cols[3].toIntOrNull(16) ?: return@mapNotNull null
                    val metric = cols[6].toIntOrNull() ?: Int.MAX_VALUE
                    // Default route: destination == 0.0.0.0, RTF_UP (0x1) | RTF_GATEWAY (0x2), non-zero gateway.
                    if (destination != "00000000" || (flags and 0x3) != 0x3) return@mapNotNull null
                    val gwHost = hexToHostOrderIpv4(gatewayHex, byteOrder) ?: return@mapNotNull null
                    if (gwHost == 0L || (gwHost ushr 24) == 127L) return@mapNotNull null
                    RouteCandidate(metric, formatHostOrderIpv4(gwHost))
                }
                .sortedBy { it.metric }
                .toList()

            return candidates.firstOrNull()?.gatewayIp
        }

        internal fun parseGatewayCandidatesFromProcNetRoute(
            routeTable: String,
            byteOrder: ByteOrder = ByteOrder.nativeOrder(),
        ): List<String> {
            data class RouteCandidate(val metric: Int, val gatewayIp: String)

            val defaultGateways = mutableListOf<RouteCandidate>()
            val onLinkFallbacks = mutableListOf<RouteCandidate>()

            for (line in routeTable.lineSequence().drop(1)) {
                val cols = line.trim().split(Regex("\\s+"))
                if (cols.size < 8) continue
                val iface = cols[0]
                val destination = cols[1]
                val gatewayHex = cols[2]
                val flags = cols[3].toIntOrNull(16) ?: continue
                val metric = cols[6].toIntOrNull() ?: Int.MAX_VALUE
                val maskHex = cols[7]

                if (destination == "00000000" && (flags and 0x3) == 0x3) {
                    val gwHost = hexToHostOrderIpv4(gatewayHex, byteOrder) ?: continue
                    if (gwHost != 0L && (gwHost ushr 24) != 127L) {
                        defaultGateways += RouteCandidate(metric, formatHostOrderIpv4(gwHost))
                    }
                    continue
                }

                // Policy-routing fallback: derive .1 gateway from first non-loopback on-link subnet.
                if (iface != "lo" && (flags and 0x1) != 0 && destination != "00000000" && maskHex != "00000000") {
                    val destHost = hexToHostOrderIpv4(destination, byteOrder) ?: continue
                    val maskHost = hexToHostOrderIpv4(maskHex, byteOrder) ?: continue
                    val netHost = destHost and maskHost
                    if (netHost == 0L || (netHost ushr 24) == 127L || maskHost == 0xFFFFFFFFL) continue
                    val gwHost = netHost or 1L
                    onLinkFallbacks += RouteCandidate(metric, formatHostOrderIpv4(gwHost))
                }
            }

            val ordered = LinkedHashSet<String>()
            defaultGateways.sortedBy { it.metric }.forEach { ordered += it.gatewayIp }
            onLinkFallbacks.sortedBy { it.metric }.forEach { ordered += it.gatewayIp }
            return ordered.toList()
        }

        private fun hexToHostOrderIpv4(hex: String, byteOrder: ByteOrder): Long? {
            if (hex.length != 8) return null
            val raw = hex.toLongOrNull(16) ?: return null
            return if (byteOrder == ByteOrder.LITTLE_ENDIAN) {
                ((raw and 0xFFL) shl 24) or
                    (((raw ushr 8) and 0xFFL) shl 16) or
                    (((raw ushr 16) and 0xFFL) shl 8) or
                    ((raw ushr 24) and 0xFFL)
            } else {
                raw and 0xFFFFFFFFL
            }
        }

        private fun formatHostOrderIpv4(ip: Long): String =
            "${(ip ushr 24) and 0xFFL}.${(ip ushr 16) and 0xFFL}.${(ip ushr 8) and 0xFFL}.${ip and 0xFFL}"

        internal fun escapeAnkiSearchTerm(value: String): String =
            value.replace("\\", "\\\\").replace("\"", "\\\"")

        internal fun stripAnkiHtml(html: String): String {
            var s = IMG_PATTERN.replace(html) { " ${it.groupValues[1]} " }
            s = STYLE_PATTERN.replace(s, "")
            s = SCRIPT_PATTERN.replace(s, "")
            s = TAG_PATTERN.replace(s, "")
            s = s.replace("&nbsp;", " ")
            s = decodeHtmlEntities(s)
            return s.trim()
        }

        private fun decodeHtmlEntities(text: String): String {
            var s = text
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
            s = NUMERIC_ENTITY_PATTERN.replace(s) { match ->
                val raw = match.groupValues[1]
                val codePoint = if (raw.startsWith("x", ignoreCase = true)) {
                    raw.substring(1).toIntOrNull(16)
                } else {
                    raw.toIntOrNull(10)
                }
                if (codePoint != null && Character.isValidCodePoint(codePoint)) {
                    String(Character.toChars(codePoint))
                } else {
                    match.value
                }
            }
            return s
        }

        private fun sanitizePreferredBaseName(value: String): String =
            value
                .replace(Regex("[^A-Za-z0-9_-]"), "_")
                .trim('_')
                .take(96)
                .ifBlank { "chimahon_media" }
    }

    private val endpointCache: ConcurrentHashMap<String, String>
        get() = if (useSharedEndpointCache) sharedResolvedEndpoints else localEndpointCache

    private val deckCache: ConcurrentHashMap<Long, String>
        get() = if (useSharedEndpointCache) sharedDeckNameById else deckNameById

    fun resolvedEndpoint(): String? = endpointCache[normalizedConfiguredUrl]

    override fun hasPermission(): Boolean = true

    override fun requiresPermissionRequest(): Boolean = false

    override suspend fun isAvailable(): Boolean = withContext(Dispatchers.IO) {
        try {
            resolveEndpoint() != null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "AnkiConnect availability check failed: ${e.message}")
            false
        }
    }

    override suspend fun deckNames(): List<String> = withContext(Dispatchers.IO) {
        try {
            invoke("deckNames").asStringList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "deckNames", e)
            emptyList()
        }
    }

    override suspend fun modelNames(): List<String> = withContext(Dispatchers.IO) {
        try {
            invoke("modelNames").asStringList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "modelNames", e)
            emptyList()
        }
    }

    override suspend fun modelFieldNames(modelName: String): List<String> = withContext(Dispatchers.IO) {
        if (modelName.isBlank()) return@withContext emptyList()
        try {
            invoke(
                "modelFieldNames",
                buildJsonObject { put("modelName", modelName) },
            ).asStringList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "modelFieldNames", e)
            emptyList()
        }
    }

    override suspend fun ensureDefaultDeckName(): String = withContext(Dispatchers.IO) {
        val defaultName = LapisPreset.DEFAULT_DECK_NAME
        val id = invoke(
            "createDeck",
            buildJsonObject { put("deck", defaultName) },
        )?.jsonPrimitive?.longOrNull
        if (id != null) {
            deckCache[id] = defaultName
        }
        defaultName
    }

    override suspend fun ensureLapisModelName(): String = withContext(Dispatchers.IO) {
        val existing = invoke("modelNames").asStringList()
        if (existing.none { it == LapisPreset.MODEL_NAME }) {
            createModel(
                modelName = LapisPreset.MODEL_NAME,
                fields = LapisPreset.fields,
                cardName = "Card 1",
                front = lapisAssetReader("front.html"),
                back = lapisAssetReader("back.html"),
                css = lapisAssetReader("styling.css"),
            )
        }
        LapisPreset.MODEL_NAME
    }

    /** Creates the Hoshi note type (hoshi-card's design) when the collection has none. */
    override suspend fun ensureHoshiModelName(): String = withContext(Dispatchers.IO) {
        val existing = invoke("modelNames").asStringList()
        if (existing.none { it == HoshiPreset.MODEL_NAME }) {
            val spec = hoshiSpecProvider()
            createModel(
                modelName = spec.name,
                fields = spec.fields,
                cardName = spec.cardName,
                front = spec.front,
                back = spec.back,
                css = spec.css,
            )
        }
        HoshiPreset.MODEL_NAME
    }

    override suspend fun getDeckId(deckName: String): Long = withContext(Dispatchers.IO) {
        val map = fetchDeckNamesAndIds()
        map[deckName] ?: throw AnkiConnectException("Deck '$deckName' not found")
    }

    override suspend fun findNotes(expression: String, modelName: String?, deckId: Long?): List<Long> =
        withContext(Dispatchers.IO) {
            val trimmed = expression.trim()
            if (trimmed.isEmpty()) return@withContext emptyList()
            try {
                val deckName = if (deckId != null) resolveDeckName(deckId) else null
                val queryParts = buildList {
                    if (!deckName.isNullOrBlank()) add("deck:\"${escapeAnkiSearchTerm(deckName)}\"")
                    if (!modelName.isNullOrBlank()) add("note:\"${escapeAnkiSearchTerm(modelName)}\"")
                    add("\"${escapeAnkiSearchTerm(trimmed)}\"")
                }
                val candidates = invoke(
                    "findNotes",
                    buildJsonObject { put("query", queryParts.joinToString(" ")) },
                ).asLongList()
                if (candidates.isEmpty()) return@withContext emptyList()

                val expected = stripAnkiHtml(trimmed)
                val matched = mutableListOf<Long>()
                for (chunk in candidates.chunked(NOTES_INFO_CHUNK_SIZE)) {
                    val infos = invoke(
                        "notesInfo",
                        buildJsonObject {
                            put(
                                "notes",
                                buildJsonArray { chunk.forEach { add(JsonPrimitive(it)) } },
                            )
                        },
                    ) as? JsonArray ?: continue

                    for (entry in infos) {
                        val obj = entry as? JsonObject ?: continue
                        val noteId = obj["noteId"]?.jsonPrimitive?.longOrNull ?: continue
                        val fieldsObj = obj["fields"] as? JsonObject ?: continue
                        val sortFieldValue = extractSortFieldValue(fieldsObj) ?: continue
                        if (stripAnkiHtml(sortFieldValue) == expected) {
                            matched += noteId
                        }
                    }
                }
                matched
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "findNotes", e)
                emptyList()
            }
        }

    override suspend fun addNote(
        deckName: String,
        modelName: String,
        fields: Map<String, String>,
        tags: List<String>,
    ): Long = withContext(Dispatchers.IO) {
        val modelFields = invoke(
            "modelFieldNames",
            buildJsonObject { put("modelName", modelName) },
        ).asStringList()

        val orderedFields = if (modelFields.isNotEmpty()) {
            linkedMapOf<String, String>().apply {
                for (name in modelFields) {
                    put(name, fields[name] ?: "")
                }
            }
        } else {
            fields
        }

        val noteObj = buildJsonObject {
            put("deckName", deckName)
            put("modelName", modelName)
            put(
                "fields",
                buildJsonObject {
                    orderedFields.forEach { (k, v) -> put(k, v) }
                },
            )
            // Duplicate checks and policies (prevent / open / overwrite / add) are enforced
            // upstream by AnkiCardCreator before addNote is invoked.
            put(
                "options",
                buildJsonObject {
                    put("allowDuplicate", true)
                },
            )
            put(
                "tags",
                buildJsonArray {
                    tags.distinct().forEach { add(JsonPrimitive(it)) }
                },
            )
        }

        val result = invoke(
            "addNote",
            buildJsonObject { put("note", noteObj) },
        )
        result?.jsonPrimitive?.longOrNull?.takeIf { it > 0L }
            ?: throw AnkiConnectException("AnkiConnect addNote returned no note ID")
    }

    override suspend fun updateNoteFields(noteId: Long, fields: Map<String, String>): Any? =
        withContext(Dispatchers.IO) {
            if (fields.isEmpty()) return@withContext null
            invoke(
                "updateNoteFields",
                buildJsonObject {
                    put(
                        "note",
                        buildJsonObject {
                            put("id", noteId)
                            put(
                                "fields",
                                buildJsonObject {
                                    fields.forEach { (k, v) -> put(k, v) }
                                },
                            )
                        },
                    )
                },
            )
        }

    override suspend fun storeMedia(filename: String, data: ByteArray): String =
        withContext(Dispatchers.IO) {
            val base64 = Base64.getEncoder().encodeToString(data)
            val result = invoke(
                action = "storeMediaFile",
                params = buildJsonObject {
                    put("filename", filename)
                    put("data", base64)
                },
                readTimeoutMs = mediaTimeoutMs,
            )
            result?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: filename
        }

    override suspend fun storeDeduplicatedMedia(filename: String, data: ByteArray): String =
        withContext(Dispatchers.IO) {
            val alreadyExists = try {
                val existing = invoke(
                    "getMediaFilesNames",
                    buildJsonObject { put("pattern", filename) },
                ).asStringList()
                existing.any { it == filename }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "storeDeduplicatedMedia lookup failed for $filename", e)
                false
            }
            if (alreadyExists) filename else storeMedia(filename, data)
        }

    override suspend fun storeMedia(source: AnkiSentenceAudioSource): String =
        withContext(Dispatchers.IO) {
            val baseName = sanitizePreferredBaseName(source.preferredBaseName)
            val extension = AnkiSentenceAudioSource.safeExtension(source.extension, "m4a")
            storeMedia("$baseName.$extension", source.data)
        }

    override fun guiBrowse(query: String) {
        if (query.isBlank()) return
        backgroundScope.launch {
            try {
                guiBrowseSuspend(query)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "guiBrowse failed", e)
            }
        }
    }

    suspend fun guiBrowseSuspend(query: String): List<Long> = withContext(Dispatchers.IO) {
        invoke(
            "guiBrowse",
            buildJsonObject { put("query", query) },
        ).asLongList()
    }

    override fun triggerSync() {
        val now = System.nanoTime()
        val prev = lastSyncTimeNs.get()
        if (prev != 0L && (now - prev) < SYNC_COOLDOWN_NS) {
            return
        }
        if (!lastSyncTimeNs.compareAndSet(prev, now)) return
        backgroundScope.launch {
            try {
                sync()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "triggerSync failed: ${e.message}")
            }
        }
    }

    suspend fun sync() = withContext(Dispatchers.IO) {
        invoke("sync", readTimeoutMs = mediaTimeoutMs)
    }

    // =========================================================================
    // Internal helpers
    // =========================================================================

    private fun createModel(
        modelName: String,
        fields: List<String>,
        cardName: String,
        front: String,
        back: String,
        css: String,
    ) {
        invoke(
            "createModel",
            buildJsonObject {
                put("modelName", modelName)
                put(
                    "inOrderFields",
                    buildJsonArray { fields.forEach { add(JsonPrimitive(it)) } },
                )
                put("css", css)
                put("isCloze", false)
                put(
                    "cardTemplates",
                    buildJsonArray {
                        add(
                            buildJsonObject {
                                put("Name", cardName)
                                put("Front", front)
                                put("Back", back)
                            },
                        )
                    },
                )
            },
        )
    }

    private fun fetchDeckNamesAndIds(): Map<String, Long> {
        val obj = invoke("deckNamesAndIds") as? JsonObject ?: return emptyMap()
        val result = linkedMapOf<String, Long>()
        for ((name, value) in obj) {
            val id = value.jsonPrimitive.longOrNull ?: continue
            result[name] = id
            deckCache[id] = name
        }
        return result
    }

    private fun resolveDeckName(deckId: Long): String? {
        deckCache[deckId]?.let { return it }
        fetchDeckNamesAndIds()
        return deckCache[deckId]
    }

    private fun extractSortFieldValue(fieldsObj: JsonObject): String? {
        var fallback: String? = null
        for ((_, rawField) in fieldsObj) {
            val fieldObj = rawField as? JsonObject ?: continue
            val value = fieldObj["value"]?.jsonPrimitive?.contentOrNull ?: continue
            if (fallback == null) fallback = value
            if (fieldObj["order"]?.jsonPrimitive?.intOrNull == 0) {
                return value
            }
        }
        return fallback
    }

    private fun resolveEndpoint(): String? {
        val gateways = gatewayCandidatesProvider?.invoke()
            ?: if (context != null) detectGatewayCandidateIps(context) else listOfNotNull(gatewayProvider())
        val candidates = buildCandidateEndpointsFromGateways(
            configuredUrl = normalizedConfiguredUrl,
            gateways = gateways,
        )
        val cached = endpointCache[normalizedConfiguredUrl]
        val ordered = if (cached != null && cached in candidates) {
            listOf(cached) + candidates.filter { it != cached }
        } else {
            candidates
        }

        val probeBody = buildRequestBody("version", null)
        for (url in ordered) {
            val ok = try {
                val response = transport.post(url, probeBody, probeTimeoutMs, probeTimeoutMs)
                parseRpcResult(response)
                true
            } catch (_: Exception) {
                false
            }
            if (ok) {
                endpointCache[normalizedConfiguredUrl] = url
                return url
            }
        }
        endpointCache.remove(normalizedConfiguredUrl)
        return null
    }

    private fun invoke(
        action: String,
        params: JsonObject? = null,
        readTimeoutMs: Int = requestTimeoutMs,
    ): JsonElement? {
        val body = buildRequestBody(action, params)
        val cached = endpointCache[normalizedConfiguredUrl]
        if (cached != null) {
            try {
                return parseRpcResult(transport.post(cached, body, requestTimeoutMs, readTimeoutMs))
            } catch (e: AnkiConnectException) {
                // Server responded with an application-level RPC error; do not re-probe.
                throw e
            } catch (_: IOException) {
                endpointCache.remove(normalizedConfiguredUrl)
            }
        }

        val endpoint = resolveEndpoint()
            ?: throw AnkiConnectException(
                "AnkiConnect is not reachable (tried ${buildCandidateEndpoints(normalizedConfiguredUrl, gatewayProvider).joinToString()})",
            )
        val response = try {
            transport.post(endpoint, body, requestTimeoutMs, readTimeoutMs)
        } catch (e: IOException) {
            endpointCache.remove(normalizedConfiguredUrl)
            throw AnkiConnectException("AnkiConnect request '$action' failed: ${e.message}", e)
        }
        return parseRpcResult(response)
    }

    private fun buildRequestBody(action: String, params: JsonObject?): String =
        buildJsonObject {
            put("action", action)
            put("version", ANKI_CONNECT_VERSION)
            if (params != null) put("params", params)
        }.toString()

    private fun parseRpcResult(responseBody: String): JsonElement? {
        val root = try {
            json.parseToJsonElement(responseBody).jsonObject
        } catch (e: Exception) {
            throw AnkiConnectException("Invalid AnkiConnect JSON response", e)
        }
        val error = root["error"]
        if (error != null && error !is JsonNull) {
            val msg = (error as? JsonPrimitive)?.contentOrNull ?: error.toString()
            throw AnkiConnectException(msg)
        }
        val result = root["result"]
        return if (result == null || result is JsonNull) null else result
    }

    private fun JsonElement?.asStringList(): List<String> =
        (this as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()

    private fun JsonElement?.asLongList(): List<Long> =
        (this as? JsonArray)?.mapNotNull { it.jsonPrimitive.longOrNull } ?: emptyList()
}
