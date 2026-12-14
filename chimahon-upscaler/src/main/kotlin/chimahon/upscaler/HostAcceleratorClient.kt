package chimahon.upscaler

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Optional HTTP client for the native host GPU inference daemon (`chimahon-gpu-accel`),
 * enabling native desktop GPU acceleration (CUDA + Vulkan) from inside desktop Android
 * containers/emulators without shipping x86_64 ORT/QNN binaries in the APK.
 *
 * - On ARM64 phones/tablets with no explicit URL configured, this client is completely inert
 *   (zero file reads, zero network calls).
 * - On x86/x86_64 environments, it auto-probes the container/emulator default IPv4 gateway
 *   parsed from `/proc/net/route` (falling back to loopback) on [DEFAULT_PORT] with a short
 *   150ms connect timeout and caches health status to avoid repeated latency.
 */
object HostAcceleratorClient {
    private const val TAG = "ChimahonHostAccel"
    const val DEFAULT_PORT = 18765
    private const val TOKEN_HEADER = "X-Chimahon-Token"

    private const val PROBE_CONNECT_TIMEOUT_MS = 150
    private const val PROBE_READ_TIMEOUT_MS = 250
    private const val INFER_CONNECT_TIMEOUT_MS = 1_500
    private const val INFER_READ_TIMEOUT_MS = 15_000

    private const val HEALTHY_TTL_MS = 60_000L
    private const val UNHEALTHY_TTL_MS = 30_000L

    data class Capabilities(
        val baseUrl: String,
        val gpuName: String,
        val upscale: Boolean,
        val detect: Boolean,
        val hayaiOcr: Boolean,
        val models: Set<String>,
    )

    data class UpscaledBitmapResult(
        val bitmap: Bitmap,
        val colorClass: PageColorClass,
        val effectiveModel: String,
    )

    private val probeLock = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var enabled: Boolean = true

    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
        }
    }

    @Volatile
    private var configuredBaseUrl: String? = null

    @Volatile
    private var configuredToken: String? = null

    @Volatile
    private var cachedCaps: Capabilities? = null

    @Volatile
    private var lastProbeElapsedMs: Long = 0L

    @Volatile
    private var lastProbeSucceeded: Boolean = false

    fun configure(baseUrl: String?, token: String? = null, enabled: Boolean = true) {
        synchronized(probeLock) {
            this.enabled = enabled
            this.configuredBaseUrl = baseUrl?.trim()?.trimEnd('/')?.ifEmpty { null }
            this.configuredToken = token?.trim()?.ifEmpty { null }
            this.cachedCaps = null
            this.lastProbeElapsedMs = 0L
            this.lastProbeSucceeded = false
        }
    }

    fun isX86Environment(): Boolean {
        val primary = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty()
        return primary == "x86_64" || primary == "x86"
    }

    fun capabilities(forceRefresh: Boolean = false): Capabilities? {
        if (!enabled) return null
        val explicit = configuredBaseUrl
        if (explicit == null && !isX86Environment()) {
            // Never probe the network on real ARM64 Android devices unless explicitly configured.
            return null
        }

        val now = SystemClock.elapsedRealtime()
        val cached = cachedCaps
        if (!forceRefresh && lastProbeElapsedMs > 0L) {
            val ttl = if (lastProbeSucceeded) HEALTHY_TTL_MS else UNHEALTHY_TTL_MS
            if (now - lastProbeElapsedMs < ttl) {
                return cached
            }
        }

        synchronized(probeLock) {
            val nowLocked = SystemClock.elapsedRealtime()
            val cachedLocked = cachedCaps
            if (!forceRefresh && lastProbeElapsedMs > 0L) {
                val ttl = if (lastProbeSucceeded) HEALTHY_TTL_MS else UNHEALTHY_TTL_MS
                if (nowLocked - lastProbeElapsedMs < ttl) {
                    return cachedLocked
                }
            }

            val candidates = if (explicit != null) {
                listOf(explicit)
            } else {
                resolveAutoCandidateUrls()
            }

            for (url in candidates) {
                val caps = probeHealth(url)
                if (caps != null) {
                    cachedCaps = caps
                    lastProbeSucceeded = true
                    lastProbeElapsedMs = SystemClock.elapsedRealtime()
                    Log.i(
                        TAG,
                        "Connected to host GPU accelerator at $url (gpu=${caps.gpuName}, " +
                            "upscale=${caps.upscale}, detect=${caps.detect}, hayai=${caps.hayaiOcr})",
                    )
                    return caps
                }
            }

            cachedCaps = null
            lastProbeSucceeded = false
            lastProbeElapsedMs = SystemClock.elapsedRealtime()
            return null
        }
    }

    fun isAvailableForUpscale(): Boolean = capabilities()?.upscale == true

    fun supportsUpscalerModel(modelName: String): Boolean =
        capabilities()?.models?.contains(modelName) == true

    fun isAvailableForDetect(): Boolean = capabilities()?.detect == true

    fun isAvailableForHayaiOcr(): Boolean = capabilities()?.hayaiOcr == true

    fun invalidateHealthCache() {
        synchronized(probeLock) {
            cachedCaps = null
            lastProbeElapsedMs = 0L
            lastProbeSucceeded = false
        }
    }

    fun upscaleToBitmap(
        inputBytes: ByteArray,
        modelName: String,
    ): UpscaledBitmapResult? {
        val caps = capabilities() ?: return null
        if (!caps.upscale) return null
        val url = "${caps.baseUrl}/v1/upscale?model=${encodeQueryValue(modelName)}&format=raw_rgba"
        return try {
            val conn = openPost(url, inputBytes.size)
            try {
                conn.outputStream.use { it.write(inputBytes) }
                val code = conn.responseCode
                if (code !in 200..299) {
                    Log.w(TAG, "Host upscale raw_rgba returned HTTP $code")
                    return null
                }
                val width = conn.getHeaderFieldInt("X-Width", 0)
                val height = conn.getHeaderFieldInt("X-Height", 0)
                val colorClass = parseColorClass(conn.getHeaderField("X-Color-Class"))
                val effectiveModel = conn.getHeaderField("X-Model")?.ifBlank { null } ?: modelName
                if (width <= 0 || height <= 0) return null

                val expectedBytes = width.toLong() * height.toLong() * 4L
                if (expectedBytes <= 0L || expectedBytes > Int.MAX_VALUE) return null
                val raw = conn.inputStream.use { it.readBytes() }
                if (raw.size.toLong() != expectedBytes) {
                    Log.w(TAG, "Host upscale raw_rgba size mismatch: got=${raw.size}, expected=$expectedBytes")
                    return null
                }

                val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                bmp.copyPixelsFromBuffer(ByteBuffer.wrap(raw))
                UpscaledBitmapResult(bmp, colorClass, effectiveModel)
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Host upscaleToBitmap failed; falling back to local engine", t)
            invalidateHealthCache()
            null
        }
    }

    fun upscaleToWebp(
        inputBytes: ByteArray,
        modelName: String,
    ): ByteArray? {
        val caps = capabilities() ?: return null
        if (!caps.upscale) return null
        val url = "${caps.baseUrl}/v1/upscale?model=${encodeQueryValue(modelName)}&format=webp"
        return try {
            val conn = openPost(url, inputBytes.size)
            try {
                conn.outputStream.use { it.write(inputBytes) }
                val code = conn.responseCode
                if (code !in 200..299) {
                    Log.w(TAG, "Host upscale webp returned HTTP $code")
                    return null
                }
                val bytes = conn.inputStream.use { it.readBytes() }
                bytes.takeIf { it.isNotEmpty() }
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Host upscaleToWebp failed; falling back to local engine", t)
            invalidateHealthCache()
            null
        }
    }

    fun detectBoxes(
        imageBytes: ByteArray,
        maxSideLen: Int,
        thresh: Float,
        boxThresh: Float,
        unclipRatio: Float,
    ): List<MangaTextDetector.DetectedBox>? {
        val caps = capabilities() ?: return null
        if (!caps.detect) return null
        val url = "${caps.baseUrl}/v1/detect" +
            "?max_side=$maxSideLen&thresh=$thresh&box_thresh=$boxThresh&unclip_ratio=$unclipRatio"
        return try {
            val conn = openPost(url, imageBytes.size)
            try {
                conn.outputStream.use { it.write(imageBytes) }
                val code = conn.responseCode
                if (code !in 200..299) {
                    Log.w(TAG, "Host detect returned HTTP $code")
                    return null
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = JSONObject(body)
                val arr = root.optJSONArray("boxes") ?: return emptyList()
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        add(
                            MangaTextDetector.DetectedBox(
                                left = obj.getDouble("l"),
                                top = obj.getDouble("t"),
                                right = obj.getDouble("r"),
                                bottom = obj.getDouble("b"),
                                isVertical = obj.optBoolean("v", false),
                            ),
                        )
                    }
                }
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Host detectBoxes failed; falling back to local detector", t)
            invalidateHealthCache()
            null
        }
    }

    fun recognizeHayaiCrops(
        encodedCrops: List<ByteArray>,
        maxPatches: Int? = null,
        maxNewTokens: Int = 128,
    ): List<String>? {
        if (encodedCrops.isEmpty()) return emptyList()
        val caps = capabilities() ?: return null
        if (!caps.hayaiOcr) return null

        val payload = encodeCropBatch(encodedCrops)
        val mpParam = if (maxPatches != null) "&max_patches=$maxPatches" else ""
        val url = "${caps.baseUrl}/v1/ocr/crops?max_new_tokens=$maxNewTokens$mpParam"
        return try {
            val conn = openPost(url, payload.size)
            try {
                conn.outputStream.use { it.write(payload) }
                val code = conn.responseCode
                if (code !in 200..299) {
                    Log.w(TAG, "Host OCR returned HTTP $code")
                    return null
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = JSONObject(body)
                val arr = root.optJSONArray("texts") ?: return null
                List(encodedCrops.size) { idx ->
                    if (idx < arr.length()) arr.optString(idx, "") else ""
                }
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Host recognizeHayaiCrops failed", t)
            invalidateHealthCache()
            null
        }
    }

    internal fun encodeCropBatch(encodedCrops: List<ByteArray>): ByteArray {
        val totalSize = 4 + encodedCrops.sumOf { 4 + it.size }
        val out = ByteArrayOutputStream(totalSize)
        val hdr = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        hdr.putInt(0, encodedCrops.size)
        out.write(hdr.array())
        for (crop in encodedCrops) {
            hdr.putInt(0, crop.size)
            out.write(hdr.array())
            out.write(crop)
        }
        return out.toByteArray()
    }

    private fun resolveAutoCandidateUrls(): List<String> {
        val candidates = LinkedHashSet<String>()
        appContext?.let { ctx ->
            for (ip in detectGatewaysFromConnectivityManager(ctx)) {
                candidates.add("http://$ip:$DEFAULT_PORT")
            }
        }
        runCatching {
            val routeFile = File("/proc/net/route")
            if (routeFile.isFile && routeFile.canRead()) {
                val content = routeFile.readText(Charsets.US_ASCII)
                for (ip in parseGatewayCandidatesFromProcRoute(content)) {
                    candidates.add("http://$ip:$DEFAULT_PORT")
                }
            }
        }
        candidates.add("http://127.0.0.1:$DEFAULT_PORT")
        return candidates.toList()
    }

    private fun detectGatewaysFromConnectivityManager(context: Context): List<String> {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching emptyList()
            val network = cm.activeNetwork ?: return@runCatching emptyList()
            val lp = cm.getLinkProperties(network) ?: return@runCatching emptyList()
            val ips = LinkedHashSet<String>()

            // 1. Explicit IPv4 default route gateway (present in ConnectivityManager even under
            //    Android policy routing where /proc/net/route only shows the main table).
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
            // 3. Non-loopback IPv4 DNS servers (container bridges frequently host DNS on the gateway)
            for (dns in lp.dnsServers) {
                if (dns is Inet4Address && !dns.isAnyLocalAddress && !dns.isLoopbackAddress) {
                    dns.hostAddress?.let { ips.add(it) }
                }
            }
            ips.toList()
        }.getOrDefault(emptyList())
    }

    internal fun parseDefaultGatewayFromProcRoute(
        content: String,
        byteOrder: ByteOrder = ByteOrder.nativeOrder(),
    ): String? {
        return parseGatewayCandidatesFromProcRoute(content, byteOrder).firstOrNull()
    }

    internal fun parseGatewayCandidatesFromProcRoute(
        content: String,
        byteOrder: ByteOrder = ByteOrder.nativeOrder(),
    ): List<String> {
        fun hexToHostOrderIpv4(hex: String): Long? {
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

        fun formatHostOrderIpv4(ip: Long): String {
            return "${(ip ushr 24) and 0xFFL}.${(ip ushr 16) and 0xFFL}.${(ip ushr 8) and 0xFFL}.${ip and 0xFFL}"
        }

        data class MetricIp(val metric: Int, val ip: String)
        val defaultGateways = mutableListOf<MetricIp>()
        val onLinkFallbacks = mutableListOf<MetricIp>()

        for (line in content.lineSequence().drop(1)) {
            val cols = line.trim().split(Regex("\\s+"))
            if (cols.size < 4) continue
            val iface = cols[0]
            val destHex = cols[1]
            val gwHex = cols[2]
            val flags = cols[3].toIntOrNull(16) ?: continue
            val metric = cols.getOrNull(6)?.toIntOrNull() ?: Int.MAX_VALUE
            val maskHex = cols.getOrNull(7)

            // 1. Default route: Destination == 0.0.0.0 with RTF_GATEWAY (0x2)
            if (destHex == "00000000" && (flags and 0x2) != 0) {
                val gwHost = hexToHostOrderIpv4(gwHex) ?: continue
                if (gwHost != 0L && (gwHost ushr 24) != 127L) {
                    defaultGateways.add(MetricIp(metric, formatHostOrderIpv4(gwHost)))
                }
                continue
            }

            // 2. Policy-routing fallback: on-link non-loopback subnet -> derive subnet .1 gateway
            if (iface != "lo" && (flags and 0x1) != 0 && destHex != "00000000" && maskHex != null && maskHex != "00000000") {
                val destHost = hexToHostOrderIpv4(destHex) ?: continue
                val maskHost = hexToHostOrderIpv4(maskHex) ?: continue
                val netHost = destHost and maskHost
                if (netHost == 0L || (netHost ushr 24) == 127L || maskHost == 0xFFFFFFFFL) continue
                val gwHost = netHost or 1L
                onLinkFallbacks.add(MetricIp(metric, formatHostOrderIpv4(gwHost)))
            }
        }

        val ordered = LinkedHashSet<String>()
        defaultGateways.sortedBy { it.metric }.forEach { ordered.add(it.ip) }
        onLinkFallbacks.sortedBy { it.metric }.forEach { ordered.add(it.ip) }
        return ordered.toList()
    }

    private fun probeHealth(baseUrl: String): Capabilities? {
        return try {
            val conn = (URL("$baseUrl/health").openConnection() as HttpURLConnection).apply {
                connectTimeout = PROBE_CONNECT_TIMEOUT_MS
                readTimeout = PROBE_READ_TIMEOUT_MS
                requestMethod = "GET"
                configuredToken?.let { setRequestProperty(TOKEN_HEADER, it) }
            }
            try {
                if (conn.responseCode !in 200..299) return null
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = JSONObject(body)
                if (root.optString("status") != "ok") return null
                val capsObj = root.optJSONObject("capabilities")
                val modelsArr = root.optJSONArray("models")
                val models = buildSet {
                    if (modelsArr != null) {
                        for (i in 0 until modelsArr.length()) {
                            add(modelsArr.optString(i))
                        }
                    }
                }
                Capabilities(
                    baseUrl = baseUrl,
                    gpuName = root.optString("gpu", "unknown"),
                    upscale = capsObj?.optBoolean("upscale", false) == true,
                    detect = capsObj?.optBoolean("detect", false) == true,
                    hayaiOcr = capsObj?.optBoolean("hayai_ocr", false) == true,
                    models = models,
                )
            } finally {
                conn.disconnect()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun openPost(url: String, contentLength: Int): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = INFER_CONNECT_TIMEOUT_MS
            readTimeout = INFER_READ_TIMEOUT_MS
            requestMethod = "POST"
            doOutput = true
            setFixedLengthStreamingMode(contentLength)
            setRequestProperty("Content-Type", "application/octet-stream")
            configuredToken?.let { setRequestProperty(TOKEN_HEADER, it) }
        }
    }

    private fun parseColorClass(value: String?): PageColorClass {
        return when (value?.uppercase()) {
            "COLOR" -> PageColorClass.COLOR
            "TINTED" -> PageColorClass.TINTED
            else -> PageColorClass.BW
        }
    }

    private fun encodeQueryValue(value: String): String {
        return java.net.URLEncoder.encode(value, "UTF-8")
    }
}
