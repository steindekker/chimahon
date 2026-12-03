package chimahon.hoshi

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import hoshi.card.jrp.ExternalSentenceModelSource
import hoshi.card.jrp.JrpAccentRows
import hoshi.card.pack.ExternalPackSource
import hoshi.card.pack.PackSource
import hoshi.card.shared.HoshiSharedData
import mihon.chimahon.BuildConfig
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

data class SharedAssetStatus(
    val assetId: String,
    val available: Boolean,
    val sizeBytes: Long,
    val version: String,
    val mimeType: String,
    val uriString: String,
    val lastModified: Long,
)

data class HoshiSharedStatus(
    val authority: String,
    val assets: Map<String, SharedAssetStatus>,
) {
    fun asset(assetId: String): SharedAssetStatus? = assets[assetId]?.takeIf { it.available }
}

/**
 * Client for Hoshi Reader's signature-protected read-only ContentProvider.
 *
 * Probes installed Hoshi Reader variants (matching our signing key) and opens its local word-audio
 * SQLite database, enrichment pack, and JRP sentence pitch model directly via [ParcelFileDescriptor]
 * without copying any files.
 */
class HoshiSharedDataClient(
    private val context: Context,
    private val preferDebug: Boolean = BuildConfig.DEBUG,
) {
    /** Queries Hoshi Reader's shared data status, or returns null if unavailable / signature mismatch. */
    fun queryStatus(): HoshiSharedStatus? {
        val pm = context.packageManager
        for (authority in HoshiSharedData.candidateAuthorities(preferDebug)) {
            if (pm.resolveContentProvider(authority, 0) == null) continue
            val status = queryAuthority(authority)
            if (status != null) return status
        }
        return null
    }

    /** Content URI for Hoshi Reader's offline local audio DB when installed and accessible, else null. */
    fun audioUri(): Uri? = queryStatus()
        ?.asset(HoshiSharedData.AssetAudio)
        ?.let { Uri.parse(it.uriString) }

    /** Opens a read-only descriptor for [uri]; null if missing or unauthorized. */
    fun openReadOnly(uri: Uri): ParcelFileDescriptor? = try {
        context.contentResolver.openFileDescriptor(uri, "r")
    } catch (e: SecurityException) {
        Log.d(TAG, "Shared provider permission denied for $uri")
        null
    } catch (e: Exception) {
        Log.w(TAG, "Failed to open shared asset $uri", e)
        null
    }

    /** Zero-copy [ExternalPackSource] backed by Hoshi Reader's enrichment pack descriptor. */
    fun asExternalPackSource(): ExternalPackSource = object : ExternalPackSource {
        override fun availableVersion(): String? = queryStatus()
            ?.asset(HoshiSharedData.AssetPack)
            ?.let { "${it.uriString}#${it.version}" }

        override fun open(): PackSource? {
            val asset = queryStatus()?.asset(HoshiSharedData.AssetPack) ?: return null
            val pfd = openReadOnly(Uri.parse(asset.uriString)) ?: return null
            return FdPackSource(pfd)
        }
    }

    /** Zero-copy [ExternalSentenceModelSource] backed by Hoshi Reader's accent + Sudachi descriptors. */
    fun asExternalSentenceModelSource(): ExternalSentenceModelSource = object : ExternalSentenceModelSource {
        override fun availableVersion(): String? {
            val status = queryStatus() ?: return null
            val accent = status.asset(HoshiSharedData.AssetSentenceAccent) ?: return null
            val dict = status.asset(HoshiSharedData.AssetSentenceDictionary) ?: return null
            return "${status.authority}:${accent.version}:${dict.version}"
        }

        override fun openAccentRows(): JrpAccentRows? {
            val asset = queryStatus()?.asset(HoshiSharedData.AssetSentenceAccent) ?: return null
            val pfd = openReadOnly(Uri.parse(asset.uriString)) ?: return null
            return FdJrpAccentRows(pfd)
        }

        override fun openDictionaryBuffer(): ByteBuffer? {
            val asset = queryStatus()?.asset(HoshiSharedData.AssetSentenceDictionary) ?: return null
            val pfd = openReadOnly(Uri.parse(asset.uriString)) ?: return null
            return pfd.use { descriptor ->
                FileInputStream(descriptor.fileDescriptor).channel.use { channel ->
                    val size = channel.size()
                    if (size <= 0L) return@use null
                    channel.map(FileChannel.MapMode.READ_ONLY, 0L, size).order(ByteOrder.LITTLE_ENDIAN)
                }
            }
        }
    }

    private fun queryAuthority(authority: String): HoshiSharedStatus? {
        val statusUri = HoshiSharedData.uri(authority, HoshiSharedData.PathStatus)
        return try {
            context.contentResolver.query(statusUri, HoshiSharedData.StatusColumns, null, null, null)?.use { cursor ->
                val idxAsset = cursor.getColumnIndex(HoshiSharedData.ColAsset)
                val idxAvailable = cursor.getColumnIndex(HoshiSharedData.ColAvailable)
                val idxSize = cursor.getColumnIndex(HoshiSharedData.ColSize)
                val idxVersion = cursor.getColumnIndex(HoshiSharedData.ColVersion)
                val idxMime = cursor.getColumnIndex(HoshiSharedData.ColMimeType)
                val idxUri = cursor.getColumnIndex(HoshiSharedData.ColUri)
                val idxLastMod = cursor.getColumnIndex(HoshiSharedData.ColLastModified)
                if (idxAsset < 0 || idxAvailable < 0 || idxUri < 0) return null

                val assets = LinkedHashMap<String, SharedAssetStatus>()
                while (cursor.moveToNext()) {
                    val assetId = cursor.getString(idxAsset) ?: continue
                    val available = cursor.getInt(idxAvailable) != 0
                    val size = if (idxSize >= 0) cursor.getLong(idxSize) else 0L
                    val version = if (idxVersion >= 0) cursor.getString(idxVersion).orEmpty() else ""
                    val mime = if (idxMime >= 0) cursor.getString(idxMime).orEmpty() else ""
                    val uriStr = cursor.getString(idxUri).orEmpty()
                    val lastMod = if (idxLastMod >= 0) cursor.getLong(idxLastMod) else 0L
                    assets[assetId] = SharedAssetStatus(
                        assetId = assetId,
                        available = available,
                        sizeBytes = size,
                        version = version,
                        mimeType = mime,
                        uriString = uriStr,
                        lastModified = lastMod,
                    )
                }
                HoshiSharedStatus(authority, assets)
            }
        } catch (e: SecurityException) {
            // Different signing key (e.g. debug vs release) — silently skip this authority.
            Log.d(TAG, "Signature mismatch for $authority")
            null
        } catch (e: Exception) {
            Log.w(TAG, "Failed to query shared provider $authority", e)
            null
        }
    }

    private companion object {
        const val TAG = "HoshiSharedDataClient"
    }
}
