package chimahon.local.ocr

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Pure-Kotlin byte-level BPE decoder matching HuggingFace `tokenizers` ByteLevel decoder
 * for Hayai OCR v2.7 Supernova (`tokenizer.json`).
 *
 * Only decoding (token IDs -> UTF-8 string) is needed on-device.
 */
internal class HayaiTokenizer private constructor(
    private val idToToken: Array<String?>,
    private val specialIds: BooleanArray,
) {
    fun decode(
        tokenIds: List<Int>,
        skipSpecialTokens: Boolean = true,
    ): String {
        if (tokenIds.isEmpty()) return ""
        val out = ByteArrayOutputStream(tokenIds.size * 4)
        for (id in tokenIds) {
            if (id < 0 || id >= idToToken.size) continue
            if (skipSpecialTokens && specialIds[id]) continue
            val token = idToToken[id] ?: continue
            for (i in token.indices) {
                val code = token[i].code
                val b = if (code < UNICODE_TO_BYTE.size) UNICODE_TO_BYTE[code] else -1
                if (b >= 0) {
                    out.write(b)
                } else {
                    // Fallback for any raw non-byte-level Unicode character
                    val bytes = token.substring(i, i + 1).toByteArray(Charsets.UTF_8)
                    out.write(bytes)
                }
            }
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }

    companion object {
        // Inverse of GPT-2's `bytes_to_unicode()` table (max codepoint = 256 + 67 = 323).
        private val UNICODE_TO_BYTE: IntArray = IntArray(512) { -1 }.apply {
            val direct = BooleanArray(256)
            for (b in 33..126) direct[b] = true
            for (b in 161..172) direct[b] = true
            for (b in 174..255) direct[b] = true

            var nextExtra = 256
            for (b in 0..255) {
                val cp = if (direct[b]) b else nextExtra++
                this[cp] = b
            }
        }

        fun fromFile(file: File): HayaiTokenizer {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val vocabObj = root.getJSONObject("model").getJSONObject("vocab")
            val addedArr = root.optJSONArray("added_tokens")

            var maxId = vocabObj.length()
            val vocabKeys = vocabObj.keys()
            while (vocabKeys.hasNext()) {
                val id = vocabObj.getInt(vocabKeys.next())
                if (id >= maxId) maxId = id + 1
            }
            if (addedArr != null) {
                for (i in 0 until addedArr.length()) {
                    val id = addedArr.getJSONObject(i).getInt("id")
                    if (id >= maxId) maxId = id + 1
                }
            }

            val idToToken = arrayOfNulls<String>(maxId)
            val specialIds = BooleanArray(maxId)

            val keys = vocabObj.keys()
            while (keys.hasNext()) {
                val token = keys.next()
                val id = vocabObj.getInt(token)
                if (id in 0 until maxId) {
                    idToToken[id] = token
                }
            }

            if (addedArr != null) {
                for (i in 0 until addedArr.length()) {
                    val obj = addedArr.getJSONObject(i)
                    val id = obj.getInt("id")
                    if (id in 0 until maxId) {
                        idToToken[id] = obj.getString("content")
                        if (obj.optBoolean("special", false)) {
                            specialIds[id] = true
                        }
                    }
                }
            }

            return HayaiTokenizer(idToToken, specialIds)
        }
    }
}
