package chimahon.hoshi

import android.os.ParcelFileDescriptor
import hoshi.card.jrp.JrpAccentRows
import hoshi.card.pack.PackMeta
import hoshi.card.pack.PackRow
import hoshi.card.pack.PackSource
import kotlinx.serialization.json.Json
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * JNI bridge into `libword_audio_jni.so`'s read-only `pread()` SQLite VFS so Chimahon can open
 * Hoshi Reader's `hoshi-pack.sqlite` and `jrp-accent.sqlite` directly from a [ParcelFileDescriptor]
 * without copying.
 */
internal object FdSqliteBridge {
    init {
        System.loadLibrary("word_audio_jni")
    }

    external fun nativeOpen(fd: Int, size: Long): Long
    external fun nativeClose(handle: Long)
    external fun nativeReadPackMeta(handle: Long): Array<Any?>?
    external fun nativeQueryPackRow(handle: Long, term: String, reading: String): Array<Any?>?
    external fun nativeReadAccentFormat(handle: Long): Int
    external fun nativeQueryAccentPositions(handle: Long, lemma: String, reading: String): String?
    external fun nativeQueryAccentReadings(handle: Long, lemma: String): Array<String>?
    external fun nativeQueryAccentByReading(handle: Long, reading: String): String?
}

/**
 * Zero-copy [PackSource] backed by a detached [ParcelFileDescriptor] opened via [FdSqliteBridge].
 * Takes ownership of [pfd] (always closed/detached).
 */
internal class FdPackSource(pfd: ParcelFileDescriptor) : PackSource {
    private val handle: AtomicLong

    override val meta: PackMeta

    init {
        val size = pfd.statSize
        if (size <= 0L) {
            pfd.close()
            throw IOException("Empty or unsized enrichment pack descriptor")
        }
        val fd = pfd.detachFd()
        val opened = FdSqliteBridge.nativeOpen(fd, size)
        if (opened == 0L) {
            throw IOException("Failed to open enrichment pack SQLite descriptor")
        }
        handle = AtomicLong(opened)
        meta = try {
            readMeta(opened)
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    override fun row(term: String, reading: String): PackRow? {
        val h = handle.get()
        if (h == 0L) return null
        val row = FdSqliteBridge.nativeQueryPackRow(h, term, reading) ?: return null
        val rowReading = row.getOrNull(0) as? String ?: return null
        val rowData = row.getOrNull(1) as? ByteArray ?: return null
        return PackRow(rowReading, rowData)
    }

    override fun close() {
        val h = handle.getAndSet(0L)
        if (h != 0L) FdSqliteBridge.nativeClose(h)
    }

    private companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun readMeta(handle: Long): PackMeta {
            val raw = FdSqliteBridge.nativeReadPackMeta(handle)
                ?: throw IOException("Unable to read enrichment pack meta table")
            val values = HashMap<String, Any>(raw.size / 2)
            var i = 0
            while (i + 1 < raw.size) {
                val k = raw[i] as? String
                val v = raw[i + 1]
                if (k != null && v != null) values[k] = v
                i += 2
            }
            return PackMeta(
                format = (values["format"] as? String)?.toIntOrNull() ?: 0,
                version = values["version"] as? String ?: "",
                builtAt = values["built_at"] as? String ?: "",
                entries = (values["entries"] as? String)?.toIntOrNull() ?: 0,
                zdict = values["zdict"] as? ByteArray ?: ByteArray(0),
                defaults = (values["defaults"] as? String)?.let {
                    json.decodeFromString<Map<String, String>>(it)
                }.orEmpty(),
                fallbackKeys = (values["fallback_keys"] as? String)?.let {
                    json.decodeFromString<List<String>>(it)
                }.orEmpty().toSet(),
                keys = (values["keys"] as? String)?.let {
                    json.decodeFromString<List<String>>(it)
                }.orEmpty(),
            )
        }
    }
}

/**
 * Zero-copy [JrpAccentRows] backed by a detached [ParcelFileDescriptor] opened via [FdSqliteBridge].
 * Takes ownership of [pfd] (always closed/detached).
 */
internal class FdJrpAccentRows(pfd: ParcelFileDescriptor) : JrpAccentRows {
    private val handle: AtomicLong

    init {
        val size = pfd.statSize
        if (size <= 0L) {
            pfd.close()
            throw IOException("Empty or unsized accent table descriptor")
        }
        val fd = pfd.detachFd()
        val opened = FdSqliteBridge.nativeOpen(fd, size)
        if (opened == 0L) {
            throw IOException("Failed to open accent table SQLite descriptor")
        }
        handle = AtomicLong(opened)
        val format = FdSqliteBridge.nativeReadAccentFormat(opened)
        if (format != EXPECTED_FORMAT) {
            close()
            throw IOException("Unsupported accent table format $format")
        }
    }

    override fun positions(lemma: String, reading: String): String? {
        val h = handle.get()
        if (h == 0L) return null
        return FdSqliteBridge.nativeQueryAccentPositions(h, lemma, reading)
    }

    override fun readings(lemma: String): List<Pair<String, String>> {
        val h = handle.get()
        if (h == 0L) return emptyList()
        val raw = FdSqliteBridge.nativeQueryAccentReadings(h, lemma) ?: return emptyList()
        if (raw.isEmpty()) return emptyList()
        return buildList(raw.size / 2) {
            var i = 0
            while (i + 1 < raw.size) {
                add(raw[i] to raw[i + 1])
                i += 2
            }
        }
    }

    override fun byReading(reading: String): String? {
        val h = handle.get()
        if (h == 0L) return null
        return FdSqliteBridge.nativeQueryAccentByReading(h, reading)
    }

    override fun close() {
        val h = handle.getAndSet(0L)
        if (h != 0L) FdSqliteBridge.nativeClose(h)
    }

    private companion object {
        const val EXPECTED_FORMAT = 1
    }
}
