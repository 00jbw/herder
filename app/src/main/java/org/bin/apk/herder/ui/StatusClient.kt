package org.bin.apk.herder.ui

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * The Status tab's read path (v0.3.8): llama-server's own monitoring
 * endpoints, plus the arithmetic the server does not do for you.
 *
 * GET /props publishes the server's global state — the loaded model,
 * the build, the context window (default_generation_settings.n_ctx)
 * and the sampling defaults actually in force. GET /slots (enabled
 * by default) publishes each slot's state. Neither reports the KV
 * cache in bytes; that figure is computed here from the model's GGUF
 * metadata (layers x KV heads x key/value lengths) and the cache
 * types the server was launched with.
 *
 * Everything here is read-only and blocking; callers run it on a
 * background thread, exactly as with [ChatClient].
 */
object StatusClient {

    fun fetchProps(port: Int): JSONObject = JSONObject(get(port, "/props"))

    fun fetchSlots(port: Int): JSONArray = JSONArray(get(port, "/slots"))

    private fun get(port: Int, path: String): String {
        val connection = URL("http://[::1]:$port$path")
            .openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 3_000
        connection.readTimeout = 5_000
        if (connection.responseCode !in 200..299) {
            throw IllegalStateException("Server returned HTTP ${connection.responseCode} for $path")
        }
        return connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    // ------------------------------------------------------------ KV math

    /**
     * Bytes per cache element for the cache types llama.cpp offers.
     * The quantised types are block formats, so these are averages
     * (block bytes / block elements): q8_0 packs 32 values into 34
     * bytes, q4_0 into 18. An unlisted type yields null and the UI
     * says so rather than guessing a size.
     */
    fun cacheElementBytes(type: String): Double? = when (type.lowercase()) {
        "f32" -> 4.0
        "f16", "bf16" -> 2.0
        "q8_0" -> 34.0 / 32
        "q5_1" -> 24.0 / 32
        "q5_0" -> 22.0 / 32
        "q4_1" -> 20.0 / 32
        "q4_0", "iq4_nl" -> 18.0 / 32
        else -> null
    }

    /** KV cache bytes for ONE full window of [nCtx] tokens. */
    fun kvCacheBytes(geometry: GgufGeometry, nCtx: Int, typeK: String, typeV: String): Long? {
        val k = cacheElementBytes(typeK) ?: return null
        val v = cacheElementBytes(typeV) ?: return null
        val perTokenPerLayer = geometry.kvHeads * (geometry.keyLength * k + geometry.valueLength * v)
        return (geometry.layers * perTokenPerLayer * nCtx).toLong()
    }

    // ------------------------------------------------------------ GGUF

    /** The KV-cache geometry of a GGUF model, from its metadata. */
    data class GgufGeometry(
        val layers: Int,
        val kvHeads: Int,
        val keyLength: Int,
        val valueLength: Int,
    )

    /**
     * Read the geometry out of a GGUF file's metadata header. Only
     * the header is touched — the walk stops as soon as every wanted
     * key is found, and the wanted keys sit near the front, long
     * before the tokenizer tables. Any inconsistency (not a GGUF,
     * an old version, a truncated file, a missing key) yields null:
     * the Status tab then shows the window in tokens and says the
     * byte figure is unavailable, rather than inventing one.
     *
     * GGUF v2 stores counts and string lengths as u32; v3 as u64.
     * Both are handled. v1 is not (it predates every model Herder
     * can run).
     */
    fun readGeometry(file: File): GgufGeometry? = runCatching {
        BufferedInputStream(FileInputStream(file)).use { input ->
            val reader = GgufReader(input)
            require(reader.readBytes(4).contentEquals(byteArrayOf('G'.code.toByte(), 'G'.code.toByte(), 'U'.code.toByte(), 'F'.code.toByte()))) {
                "not a GGUF file"
            }
            val version = reader.readU32().toInt()
            require(version == 2 || version == 3) { "GGUF version $version" }
            val wide = version == 3
            reader.skip(if (wide) 8 else 4) // tensor count — not needed here
            val kvCount = if (wide) reader.readU64() else reader.readU32()

            var architecture: String? = null
            var layers: Long? = null
            var heads: Long? = null
            var kvHeads: Long? = null
            var embedding: Long? = null
            var keyLength: Long? = null
            var valueLength: Long? = null

            var i = 0L
            while (i < kvCount) {
                i++
                val key = reader.readString(wide)
                val type = reader.readU32().toInt()
                // The architecture names every other key, and it is
                // itself one of the first entries; until it is known
                // the specific keys can't be matched, so values are
                // read generically and only the string is kept.
                val arch = architecture
                when {
                    key == "general.architecture" -> {
                        architecture = reader.readValue(type, wide) as? String
                    }
                    arch != null && key == "$arch.block_count" ->
                        layers = (reader.readValue(type, wide) as? Number)?.toLong()
                    arch != null && key == "$arch.attention.head_count" ->
                        heads = (reader.readValue(type, wide) as? Number)?.toLong()
                    arch != null && key == "$arch.attention.head_count_kv" ->
                        kvHeads = (reader.readValue(type, wide) as? Number)?.toLong()
                    arch != null && key == "$arch.embedding_length" ->
                        embedding = (reader.readValue(type, wide) as? Number)?.toLong()
                    arch != null && key == "$arch.attention.key_length" ->
                        keyLength = (reader.readValue(type, wide) as? Number)?.toLong()
                    arch != null && key == "$arch.attention.value_length" ->
                        valueLength = (reader.readValue(type, wide) as? Number)?.toLong()
                    else -> reader.skipValue(type, wide)
                }
                if (architecture != null && layers != null && (kvHeads != null || heads != null) &&
                    (keyLength != null || (embedding != null && heads != null))
                ) break
            }

            val layerCount = layers ?: return null
            val kv = kvHeads ?: heads ?: return null
            val keyLen = keyLength ?: run {
                val h = heads ?: return null
                val e = embedding ?: return null
                e / h
            }
            GgufGeometry(
                layers = layerCount.toInt(),
                kvHeads = kv.toInt(),
                keyLength = keyLen.toInt(),
                valueLength = (valueLength ?: keyLen).toInt(),
            )
        }
    }.getOrNull()

    /** Little-endian cursor over a GGUF header stream. */
    private class GgufReader(private val input: BufferedInputStream) {
        fun readBytes(count: Int): ByteArray {
            // A manual loop, not readNBytes: Herder runs on API 28
            // devices whose InputStream predates it.
            val bytes = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val read = input.read(bytes, offset, count - offset)
                require(read != -1) { "unexpected end of GGUF header" }
                offset += read
            }
            return bytes
        }

        fun skip(count: Long) {
            var remaining = count
            while (remaining > 0) {
                val skipped = input.skip(remaining)
                if (skipped <= 0) {
                    require(input.read() != -1) { "unexpected end of GGUF header" }
                    remaining--
                } else {
                    remaining -= skipped
                }
            }
        }

        fun readU32(): Long {
            val b = readBytes(4)
            return (b[0].toLong() and 0xFF) or ((b[1].toLong() and 0xFF) shl 8) or
                ((b[2].toLong() and 0xFF) shl 16) or ((b[3].toLong() and 0xFF) shl 24)
        }

        fun readU64(): Long {
            val b = readBytes(8)
            var value = 0L
            for (i in 7 downTo 0) value = (value shl 8) or (b[i].toLong() and 0xFF)
            return value
        }

        fun readString(wide: Boolean): String {
            val length = if (wide) readU64() else readU32()
            require(length in 0..1_000_000) { "implausible GGUF string length $length" }
            return readBytes(length.toInt()).toString(Charsets.UTF_8)
        }

        /** Scalar sizes by GGUF value type (string/array handled by callers). */
        private fun scalarSize(type: Int): Long = when (type) {
            0, 1, 7 -> 1 // u8, i8, bool
            2, 3 -> 2 // u16, i16
            4, 5, 6 -> 4 // u32, i32, f32
            10, 11, 12 -> 8 // u64, i64, f64
            else -> throw IllegalArgumentException("not a scalar GGUF type: $type")
        }

        /** Read a value, returning the ones the geometry walk keeps. */
        fun readValue(type: Int, wide: Boolean): Any? = when (type) {
            8 -> readString(wide)
            0, 1, 2, 3, 4, 5, 10, 11 -> {
                val bytes = readBytes(scalarSize(type).toInt())
                var value = 0L
                for (i in bytes.indices.reversed()) value = (value shl 8) or (bytes[i].toLong() and 0xFF)
                value
            }
            6, 12 -> {
                skip(scalarSize(type))
                null
            }
            7 -> {
                skip(1)
                null
            }
            9 -> {
                skipValue(type, wide)
                null
            }
            else -> throw IllegalArgumentException("unknown GGUF value type: $type")
        }

        fun skipValue(type: Int, wide: Boolean) {
            when (type) {
                8 -> {
                    val length = if (wide) readU64() else readU32()
                    skip(length)
                }
                9 -> {
                    val elementType = readU32().toInt()
                    val count = if (wide) readU64() else readU32()
                    if (elementType == 8) {
                        var j = 0L
                        while (j < count) {
                            j++
                            val length = if (wide) readU64() else readU32()
                            skip(length)
                        }
                    } else {
                        skip(scalarSize(elementType) * count)
                    }
                }
                else -> skip(scalarSize(type))
            }
        }
    }
}
