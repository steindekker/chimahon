package chimahon.anki

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/** The max bytes we'll attach for a web image (guards against multi-MB originals). */
internal const val ANKI_MAX_IMAGE_BYTES = 8 * 1024 * 1024

private const val REMOTE_IMAGE_TIMEOUT_MS = 8_000
private const val REMOTE_IMAGE_TAG = "AnkiRemoteImage"
private const val REMOTE_IMAGE_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

/**
 * Validates a fetched web image and derives its media filename. Null = reject (non-image type or
 * oversize). Pure; the actual fetch is the caller's. Matches Hoshi Reader's `validateAnkiImageBytes`.
 */
internal fun validateAnkiImageBytes(
    url: String,
    contentType: String?,
    data: ByteArray,
    maxBytes: Int = ANKI_MAX_IMAGE_BYTES,
): String? {
    if (contentType == null || !contentType.startsWith("image/", ignoreCase = true)) return null
    if (data.isEmpty() || data.size > maxBytes) return null
    val ext = runCatching { URL(url).path }
        .getOrDefault(url.substringBefore('?'))
        .substringAfterLast('.', missingDelimiterValue = "")
        .lowercase()
        .takeIf { it in setOf("png", "jpg", "jpeg", "gif", "webp", "avif") }
        ?: "jpg"
    return "hoshi_img_${data.contentHashCode()}.$ext"
}

/** Downloads and validates a remote image URL for Anki attachment. Returns null on any failure. */
internal suspend fun fetchRemoteImagePayload(url: String): PreparedAnkiMediaPayload? =
    withContext(Dispatchers.IO) {
        runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = REMOTE_IMAGE_TIMEOUT_MS
                readTimeout = REMOTE_IMAGE_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", REMOTE_IMAGE_USER_AGENT)
                setRequestProperty("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            }
            val contentType: String?
            val data: ByteArray
            try {
                if (conn.responseCode !in 200..299) {
                    Log.w(REMOTE_IMAGE_TAG, "Remote image returned HTTP ${conn.responseCode} for $url")
                    return@withContext null
                }
                contentType = conn.contentType
                data = conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
            val filename = validateAnkiImageBytes(url, contentType, data) ?: run {
                Log.w(REMOTE_IMAGE_TAG, "Remote image rejected: type=$contentType bytes=${data.size}")
                return@withContext null
            }
            PreparedAnkiMediaPayload(filename = filename, data = data)
        }.onFailure {
            Log.w(REMOTE_IMAGE_TAG, "Failed to fetch remote image", it)
        }.getOrNull()
    }
