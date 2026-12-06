package chimahon.upscaler

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Downloads AOT-compiled Hexagon v81 QNN context binaries on demand from a Hoshi pack-server
 * (`upscaler.json` manifest) with SHA-256 verification and HTTP Range resume.
 *
 * Keeps the APK free of the 83 MB `libQnnHtpPrepare.so` compiler when AOT binaries are served,
 * turning a 23s first-run on-device compilation into a ~400ms context load.
 *
 * No server URLs or tokens are hardcoded; callers pass the user's configured catalog base URL
 * and optional X-Hoshi-Token.
 */
object QnnModelStore {
    private const val TAG = "ChimahonQnnStore"
    private const val TOKEN_HEADER = "X-Hoshi-Token"

    data class ArtifactFile(
        val file: String,
        val size: Long,
        val sha256: String,
    )

    data class ModelEntry(
        val id: String,
        val soc: String,
        val tile: Int,
        val files: List<ArtifactFile>,
    )

    suspend fun fetchManifest(baseUrl: String, token: String? = null): List<ModelEntry> = withContext(Dispatchers.IO) {
        val cleanBase = baseUrl.trimEnd('/')
        val conn = openConnection("$cleanBase/upscaler.json", token)
        try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${conn.responseCode} fetching upscaler.json")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val root = JSONObject(body)
            val arr = root.optJSONArray("models") ?: return@withContext emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val filesArr = obj.getJSONArray("files")
                    val files = buildList {
                        for (j in 0 until filesArr.length()) {
                            val fObj = filesArr.getJSONObject(j)
                            add(
                                ArtifactFile(
                                    file = fObj.getString("file"),
                                    size = fObj.getLong("size"),
                                    sha256 = fObj.getString("sha256").lowercase(),
                                ),
                            )
                        }
                    }
                    add(
                        ModelEntry(
                            id = obj.getString("id"),
                            soc = obj.optString("soc", "v81"),
                            tile = obj.optInt("tile", 384),
                            files = files,
                        ),
                    )
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    suspend fun downloadModel(
        context: Context,
        baseUrl: String,
        entry: ModelEntry,
        token: String? = null,
        onProgress: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        val outDir = File(context.applicationContext.filesDir, "upscaler").apply { mkdirs() }
        val cleanBase = baseUrl.trimEnd('/')
        val totalBytes = entry.files.sumOf { it.size }.coerceAtLeast(1L)
        var completedPrior = 0L

        for (af in entry.files) {
            val dest = File(outDir, af.file)
            if (dest.isFile && dest.length() == af.size && sha256(dest) == af.sha256) {
                completedPrior += af.size
                onProgress?.invoke(completedPrior, totalBytes)
                continue
            }

            val partial = File(outDir, "${af.file}.partial")
            val existing = if (partial.isFile) partial.length().coerceAtMost(af.size) else 0L
            val conn = openConnection("$cleanBase/${af.file}", token).apply {
                if (existing > 0L) {
                    setRequestProperty("Range", "bytes=$existing-")
                }
            }
            try {
                val code = conn.responseCode
                val append = code == 206 && existing > 0L
                if (code !in 200..299 && code != 206) {
                    Log.e(TAG, "HTTP $code downloading ${af.file}")
                    return@withContext false
                }
                var written = if (append) existing else 0L
                conn.inputStream.use { input ->
                    FileOutputStream(partial, append).use { output ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            written += n
                            onProgress?.invoke(completedPrior + written, totalBytes)
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }

            val actualHash = sha256(partial)
            if (actualHash != af.sha256) {
                Log.e(TAG, "SHA-256 mismatch for ${af.file}: expected=${af.sha256}, actual=$actualHash")
                partial.delete()
                return@withContext false
            }
            if (!partial.renameTo(dest)) {
                partial.copyTo(dest, overwrite = true)
                partial.delete()
            }
            completedPrior += af.size
            onProgress?.invoke(completedPrior, totalBytes)
            Log.i(TAG, "Verified AOT QNN artifact ${af.file} (${af.size} bytes)")
        }
        true
    }

    private fun openConnection(url: String, token: String?): HttpURLConnection {
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            requestMethod = "GET"
            if (!token.isNullOrBlank()) {
                setRequestProperty(TOKEN_HEADER, token)
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
