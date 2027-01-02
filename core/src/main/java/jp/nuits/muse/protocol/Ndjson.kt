package jp.nuits.muse.protocol

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.StringReader

private fun parseStrictNumber(raw: String): Number {
    if (raw.indexOf('.') < 0 && raw.indexOf('e') < 0 && raw.indexOf('E') < 0) {
        raw.toIntOrNull()?.let { return it }
        raw.toLongOrNull()?.let { return it }
    }
    val d = raw.toDouble()
    if (!d.isFinite()) throw IOException("Non-finite JSON number: $raw")
    return d
}

private fun readStrictValue(reader: JsonReader): Any = when (reader.peek()) {
    JsonToken.BEGIN_OBJECT -> readStrictObject(reader)
    JsonToken.BEGIN_ARRAY -> readStrictArray(reader)
    JsonToken.STRING -> reader.nextString()
    JsonToken.NUMBER -> parseStrictNumber(reader.nextString())
    JsonToken.BOOLEAN -> reader.nextBoolean()
    JsonToken.NULL -> {
        reader.nextNull()
        JSONObject.NULL
    }
    else -> throw IOException("Unexpected JSON token: ${reader.peek()}")
}

private fun readStrictArray(reader: JsonReader): JSONArray {
    reader.beginArray()
    val arr = JSONArray()
    while (reader.hasNext()) {
        arr.put(readStrictValue(reader))
    }
    reader.endArray()
    return arr
}

private fun readStrictObject(reader: JsonReader): JSONObject {
    reader.beginObject()
    val obj = JSONObject()
    while (reader.hasNext()) {
        val name = reader.nextName()
        obj.put(name, readStrictValue(reader))
    }
    reader.endObject()
    return obj
}

/** Android's JSONObject also accepts unquoted keys, comments and trailing data. */
fun strictObject(text: String): JSONObject {
    JsonReader(StringReader(text)).use { reader ->
        reader.strictness = Strictness.STRICT
        if (reader.peek() != JsonToken.BEGIN_OBJECT) throw IOException("Expected a JSON object")
        val obj = readStrictObject(reader)
        if (reader.peek() != JsonToken.END_DOCUMENT) throw IOException("Trailing JSON data")
        return obj
    }
}

private fun isJsonWhitespaceOnly(s: String): Boolean {
    for (i in 0 until s.length) {
        when (s[i]) {
            ' ', '\t', '\r', '\n' -> Unit
            else -> return false
        }
    }
    return true
}

internal class NdjsonReader(private val maxLineBytes: Int) {
    init { require(maxLineBytes > 0) }
    private val pending = ByteArrayOutputStream()

    suspend fun feed(chunk: ByteArray, receive: suspend (JSONObject) -> Boolean): Boolean {
        var start = 0
        for (i in chunk.indices) {
            if (chunk[i] != '\n'.code.toByte()) continue
            val lineLen = i + 1 - start
            val raw = if (pending.size() == 0) {
                if (lineLen > maxLineBytes) throw IOException("NDJSON line too large")
                chunk.decodeToString(start, i + 1, throwOnInvalidSequence = true)
            } else {
                append(chunk, start, lineLen)
                val s = pending.toByteArray().decodeToString(throwOnInvalidSequence = true)
                pending.reset()
                s
            }
            if (!isJsonWhitespaceOnly(raw)) {
                val clean = if (raw.isNotEmpty() && raw[0] == '\uFEFF') raw.substring(1) else raw
                if (!receive(strictObject(clean))) return false
            }
            start = i + 1
        }
        if (start < chunk.size) append(chunk, start, chunk.size - start)
        return true
    }

    private fun append(bytes: ByteArray, offset: Int, count: Int) {
        if (count > maxLineBytes - pending.size()) throw IOException("NDJSON line too large")
        pending.write(bytes, offset, count)
    }

    fun finish() {
        if (pending.size() != 0) throw IOException("Response ended within an NDJSON record")
    }
}

/** Reads bounded UTF-8 objects through LF, including the last record. Return false to stop early. */
suspend fun DuplexNoiseStream.readNdjson(
    maxLineBytes: Int = 1024 * 1024,
    receive: suspend (JSONObject) -> Boolean,
) {
    val reader = NdjsonReader(maxLineBytes)
    while (true) {
        val chunk = readChunk() ?: break
        if (!reader.feed(chunk, receive)) return
    }
    reader.finish()
}
