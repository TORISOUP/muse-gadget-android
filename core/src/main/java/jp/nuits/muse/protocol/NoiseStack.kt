package jp.nuits.muse.protocol

import org.bouncycastle.math.ec.rfc7748.X25519
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.locks.ReentrantLock
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.withLock

class ProtoException(message: String) : IllegalArgumentException(message)
class NoiseProtocolException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

object NoiseProto {
    const val WIRE_VARINT = 0
    const val WIRE_FIXED64 = 1
    const val WIRE_DELIMITED = 2
    const val WIRE_FIXED32 = 5

    private const val MAX_FIELD_NUMBER = (1 shl 29) - 1

    private fun validFieldNumber(fieldNumber: Int): Boolean =
        fieldNumber in 1..MAX_FIELD_NUMBER && fieldNumber !in 19000..19999

    internal fun varintSize(unsignedValue: Long): Int {
        var v = unsignedValue
        var size = 1
        while (true) {
            v = v ushr 7
            if (v == 0L) return size
            size++
        }
    }

    internal fun writeVarint(dst: ByteArray, offset: Int, unsignedValue: Long): Int {
        var pos = offset
        var v = unsignedValue
        while (true) {
            val b = (v and 0x7FL).toInt()
            v = v ushr 7
            if (v != 0L) {
                dst[pos++] = (b or 0x80).toByte()
            } else {
                dst[pos++] = b.toByte()
                return pos
            }
        }
    }

    internal fun keyValue(fieldNumber: Int, wireType: Int): Long =
        (fieldNumber.toLong() shl 3) or wireType.toLong()

    internal fun keySize(fieldNumber: Int, wireType: Int): Int =
        varintSize(keyValue(fieldNumber, wireType))

    internal fun delimitedHeaderSize(fieldNumber: Int, payloadLen: Int): Int =
        keySize(fieldNumber, WIRE_DELIMITED) + varintSize(payloadLen.toLong())

    internal fun writeDelimitedHeader(dst: ByteArray, offset: Int, fieldNumber: Int, payloadLen: Int): Int {
        var pos = writeVarint(dst, offset, keyValue(fieldNumber, WIRE_DELIMITED))
        pos = writeVarint(dst, pos, payloadLen.toLong())
        return pos
    }

    fun encodeVarint(unsignedValue: Long): ByteArray {
        val out = ByteArray(varintSize(unsignedValue))
        writeVarint(out, 0, unsignedValue)
        return out
    }

    fun encodeKey(fieldNumber: Int, wireType: Int): ByteArray {
        if (!validFieldNumber(fieldNumber)) throw ProtoException("Invalid field number: $fieldNumber")
        if (wireType !in intArrayOf(WIRE_VARINT, WIRE_FIXED64, WIRE_DELIMITED, WIRE_FIXED32)) {
            throw ProtoException("Invalid wire type: $wireType")
        }
        return encodeVarint(keyValue(fieldNumber, wireType))
    }

    fun varintField(fieldNumber: Int, unsignedValue: Long): ByteArray {
        if (!validFieldNumber(fieldNumber)) throw ProtoException("Invalid field number: $fieldNumber")
        val k = keyValue(fieldNumber, WIRE_VARINT)
        val out = ByteArray(varintSize(k) + varintSize(unsignedValue))
        val pos = writeVarint(out, 0, k)
        writeVarint(out, pos, unsignedValue)
        return out
    }

    fun int64Field(fieldNumber: Int, value: Long): ByteArray = varintField(fieldNumber, value)

    fun int32Field(fieldNumber: Int, value: Int): ByteArray = varintField(fieldNumber, value.toLong())

    fun uint32Field(fieldNumber: Int, value: Long): ByteArray {
        if (value < 0L || value > 0xFFFFFFFFL) throw ProtoException("uint32 out of range")
        return varintField(fieldNumber, value)
    }

    fun boolField(fieldNumber: Int, value: Boolean): ByteArray =
        varintField(fieldNumber, if (value) 1L else 0L)

    fun delimitedField(fieldNumber: Int, payload: ByteArray): ByteArray {
        if (!validFieldNumber(fieldNumber)) throw ProtoException("Invalid field number: $fieldNumber")
        val hdrSize = delimitedHeaderSize(fieldNumber, payload.size)
        val out = ByteArray(hdrSize + payload.size)
        val pos = writeDelimitedHeader(out, 0, fieldNumber, payload.size)
        System.arraycopy(payload, 0, out, pos, payload.size)
        return out
    }

    fun stringField(fieldNumber: Int, value: String): ByteArray =
        delimitedField(fieldNumber, value.toByteArray(Charsets.UTF_8))

    fun bytesField(fieldNumber: Int, value: ByteArray): ByteArray =
        delimitedField(fieldNumber, value)

    /** Zero-allocation bounded protobuf reader over [data]`[pos, limit)`. */
    internal class Cursor(val data: ByteArray, var pos: Int, val limit: Int) {
        var fieldNumber: Int = 0
        var wireType: Int = 0

        fun hasRemaining(): Boolean = pos < limit

        fun readVarint(): Long {
            var value = 0L
            var shift = 0
            var offset = pos
            val end = limit
            for (i in 0 until 10) {
                if (offset >= end) throw ProtoException("Truncated varint")
                val b = data[offset].toInt() and 0xFF
                offset += 1
                if (i == 9 && (b and 0xFE) != 0) throw ProtoException("Malformed varint")
                value = value or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) {
                    pos = offset
                    return value
                }
                shift += 7
            }
            throw ProtoException("Malformed varint")
        }

        fun readKey() {
            val key = readVarint()
            if (key < 0L || key > Int.MAX_VALUE.toLong()) throw ProtoException("Invalid key")
            val fn = (key ushr 3).toInt()
            val wt = (key and 0x07L).toInt()
            if (!validFieldNumber(fn)) throw ProtoException("Invalid field number")
            if (wt != WIRE_VARINT && wt != WIRE_FIXED64 && wt != WIRE_DELIMITED && wt != WIRE_FIXED32) {
                throw ProtoException("Invalid wire type")
            }
            fieldNumber = fn
            wireType = wt
        }

        /** Advances past a delimited field and returns its payload length; payload sits at `[pos - len, pos)`. */
        fun readDelimitedLength(): Int {
            val lenUnsigned = readVarint()
            if (lenUnsigned < 0L || lenUnsigned > (limit - pos).toLong()) {
                throw ProtoException("Truncated delimited field")
            }
            val len = lenUnsigned.toInt()
            pos += len
            return len
        }

        fun readDelimitedBytes(): ByteArray {
            val len = readDelimitedLength()
            return if (len == 0) EMPTY_BYTES else data.copyOfRange(pos - len, pos)
        }

        fun readUtf8String(): String {
            val len = readDelimitedLength()
            return if (len == 0) "" else data.decodeToString(pos - len, pos, throwOnInvalidSequence = true)
        }

        fun skipField(wt: Int) {
            when (wt) {
                WIRE_VARINT -> readVarint()
                WIRE_FIXED64 -> {
                    val next = pos + 8
                    if (next > limit) throw ProtoException("Truncated fixed64")
                    pos = next
                }
                WIRE_DELIMITED -> readDelimitedLength()
                WIRE_FIXED32 -> {
                    val next = pos + 4
                    if (next > limit) throw ProtoException("Truncated fixed32")
                    pos = next
                }
                else -> throw ProtoException("Invalid wire type")
            }
        }
    }

    internal val EMPTY_BYTES = ByteArray(0)

    fun readVarint(data: ByteArray, startOffset: Int): Pair<Long, Int> {
        var value = 0L
        var shift = 0
        var offset = startOffset
        for (i in 0 until 10) {
            if (offset >= data.size) throw ProtoException("Truncated varint")
            val b = data[offset].toInt() and 0xFF
            offset += 1
            if (i == 9 && (b and 0xFE) != 0) throw ProtoException("Malformed varint")
            value = value or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) {
                return value to offset
            }
            shift += 7
        }
        throw ProtoException("Malformed varint")
    }

    fun decodeInt32(unsignedWire: Long): Int {
        val signed = unsignedWire // two's complement in 64-bit signed Long!
        if (signed < Int.MIN_VALUE.toLong() || signed > Int.MAX_VALUE.toLong()) {
            throw ProtoException("int32 out of range")
        }
        return signed.toInt()
    }

    fun decodeUint32(unsignedWire: Long): Long {
        if (unsignedWire < 0L || unsignedWire > 0xFFFFFFFFL) {
            throw ProtoException("uint32 out of range")
        }
        return unsignedWire
    }

    fun readKey(data: ByteArray, offset: Int): Triple<Int, Int, Int> {
        val (key, next) = readVarint(data, offset)
        if (key < 0L || key > Int.MAX_VALUE.toLong()) throw ProtoException("Invalid key")
        val fieldNumber = (key ushr 3).toInt()
        val wireType = (key and 0x07L).toInt()
        if (!validFieldNumber(fieldNumber)) throw ProtoException("Invalid field number")
        if (wireType !in intArrayOf(WIRE_VARINT, WIRE_FIXED64, WIRE_DELIMITED, WIRE_FIXED32)) {
            throw ProtoException("Invalid wire type")
        }
        return Triple(fieldNumber, wireType, next)
    }

    fun readDelimited(data: ByteArray, offset: Int): Pair<ByteArray, Int> {
        val (lenUnsigned, bodyStart) = readVarint(data, offset)
        if (lenUnsigned < 0L || lenUnsigned > (data.size - bodyStart).toLong()) {
            throw ProtoException("Truncated delimited field")
        }
        val end = bodyStart + lenUnsigned.toInt()
        return data.copyOfRange(bodyStart, end) to end
    }

    fun skipField(data: ByteArray, offset: Int, wireType: Int): Int = when (wireType) {
        WIRE_VARINT -> readVarint(data, offset).second
        WIRE_FIXED64 -> (offset + 8).also { if (it > data.size) throw ProtoException("Truncated fixed64") }
        WIRE_DELIMITED -> readDelimited(data, offset).second
        WIRE_FIXED32 -> (offset + 4).also { if (it > data.size) throw ProtoException("Truncated fixed32") }
        else -> throw ProtoException("Invalid wire type")
    }
}

data class NoiseTransportFrame(
    val chunkId: Long = 0L,
    val chunkIndex: Long = 0L,
    val totalChunks: Long = 1L,
    val payload: ByteArray = ByteArray(0),
)

object NoiseFraming {
    const val MAX_CHUNK_PAYLOAD = 65489
    const val MAX_PENDING_ASSEMBLIES = 16
    const val MAX_TOTAL_CHUNKS = 256L
    const val MAX_ASSEMBLY_BYTES = 16 * 1024 * 1024
    const val ASSEMBLY_TTL_MS = 60_000L
    private val rng = SecureRandom()

    internal fun nextChunkId(): Long = rng.nextLong()

    internal fun noiseFrameHeaderSize(chunkId: Long, chunkIndex: Long, totalChunks: Long, payloadLen: Int): Int {
        var size = 0
        if (chunkId != 0L) size += 1 + NoiseProto.varintSize(chunkId)
        if (chunkIndex != 0L) {
            if (chunkIndex < 0L || chunkIndex > 0xFFFFFFFFL) throw ProtoException("uint32 out of range")
            size += 1 + NoiseProto.varintSize(chunkIndex)
        }
        if (totalChunks != 0L) {
            if (totalChunks < 0L || totalChunks > 0xFFFFFFFFL) throw ProtoException("uint32 out of range")
            size += 1 + NoiseProto.varintSize(totalChunks)
        }
        if (payloadLen > 0) size += NoiseProto.delimitedHeaderSize(4, payloadLen)
        return size
    }

    internal fun writeNoiseFrameHeader(
        dst: ByteArray,
        offset: Int,
        chunkId: Long,
        chunkIndex: Long,
        totalChunks: Long,
        payloadLen: Int,
    ): Int {
        var pos = offset
        if (chunkId != 0L) {
            dst[pos++] = (1 shl 3).toByte()
            pos = NoiseProto.writeVarint(dst, pos, chunkId)
        }
        if (chunkIndex != 0L) {
            dst[pos++] = (2 shl 3).toByte()
            pos = NoiseProto.writeVarint(dst, pos, chunkIndex)
        }
        if (totalChunks != 0L) {
            dst[pos++] = (3 shl 3).toByte()
            pos = NoiseProto.writeVarint(dst, pos, totalChunks)
        }
        if (payloadLen > 0) {
            pos = NoiseProto.writeDelimitedHeader(dst, pos, 4, payloadLen)
        }
        return pos
    }

    fun encodeNoiseFrame(frame: NoiseTransportFrame): ByteArray {
        val payloadLen = frame.payload.size
        val hdrSize = noiseFrameHeaderSize(frame.chunkId, frame.chunkIndex, frame.totalChunks, payloadLen)
        val out = ByteArray(hdrSize + payloadLen)
        val pos = writeNoiseFrameHeader(out, 0, frame.chunkId, frame.chunkIndex, frame.totalChunks, payloadLen)
        if (payloadLen > 0) System.arraycopy(frame.payload, 0, out, pos, payloadLen)
        return out
    }

    fun decodeNoiseFrame(data: ByteArray): NoiseTransportFrame {
        var chunkId = 0L
        var chunkIndex = 0L
        var totalChunks = 1L
        var payloadStart = 0
        var payloadLen = 0
        val c = NoiseProto.Cursor(data, 0, data.size)
        while (c.hasRemaining()) {
            c.readKey()
            when (c.fieldNumber) {
                1 -> {
                    if (c.wireType != NoiseProto.WIRE_VARINT) throw ProtoException("chunk_id wrong wire type")
                    chunkId = c.readVarint()
                }
                2 -> {
                    if (c.wireType != NoiseProto.WIRE_VARINT) throw ProtoException("chunk_index wrong wire type")
                    chunkIndex = NoiseProto.decodeUint32(c.readVarint())
                }
                3 -> {
                    if (c.wireType != NoiseProto.WIRE_VARINT) throw ProtoException("total_chunks wrong wire type")
                    totalChunks = NoiseProto.decodeUint32(c.readVarint())
                }
                4 -> {
                    if (c.wireType != NoiseProto.WIRE_DELIMITED) throw ProtoException("payload wrong wire type")
                    payloadLen = c.readDelimitedLength()
                    payloadStart = c.pos - payloadLen
                }
                else -> c.skipField(c.wireType)
            }
        }
        val payload = if (payloadLen == 0) NoiseProto.EMPTY_BYTES else data.copyOfRange(payloadStart, payloadStart + payloadLen)
        return NoiseTransportFrame(chunkId, chunkIndex, totalChunks, payload)
    }

    fun encodeNoiseFrames(data: ByteArray, chunkId: Long? = null): List<ByteArray> {
        val selectedId = chunkId ?: rng.nextLong()
        val totalChunks = maxOf(1, (data.size + MAX_CHUNK_PAYLOAD - 1) / MAX_CHUNK_PAYLOAD)
        require(totalChunks.toLong() <= MAX_TOTAL_CHUNKS) { "Payload too large for noise framing" }
        if (data.isEmpty()) {
            val hdrSize = noiseFrameHeaderSize(selectedId, 0L, 1L, 0)
            val out = ByteArray(hdrSize)
            writeNoiseFrameHeader(out, 0, selectedId, 0L, 1L, 0)
            return listOf(out)
        }
        val frames = ArrayList<ByteArray>(totalChunks)
        for (idx in 0 until totalChunks) {
            val start = idx * MAX_CHUNK_PAYLOAD
            val len = minOf(MAX_CHUNK_PAYLOAD, data.size - start)
            val hdrSize = noiseFrameHeaderSize(selectedId, idx.toLong(), totalChunks.toLong(), len)
            val out = ByteArray(hdrSize + len)
            val pos = writeNoiseFrameHeader(out, 0, selectedId, idx.toLong(), totalChunks.toLong(), len)
            System.arraycopy(data, start, out, pos, len)
            frames.add(out)
        }
        return frames
    }

    class Decoder(private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
        private class Assembly(
            val total: Int,
            val createdAtMs: Long,
            val chunks: MutableMap<Int, ByteArray> = HashMap(),
            var totalBytes: Int = 0,
        )

        private val pending = LinkedHashMap<Long, Assembly>()
        private var poisoned = false

        internal class Slice(val data: ByteArray, val start: Int, val end: Int)

        internal fun decodeSlice(frameBytes: ByteArray): Slice? {
            if (poisoned) throw IllegalStateException("NoiseFrameDecoder poisoned")
            try {
                var chunkId = 0L
                var chunkIndex = 0L
                var totalChunks = 1L
                var payloadStart = 0
                var payloadLen = 0
                val c = NoiseProto.Cursor(frameBytes, 0, frameBytes.size)
                while (c.hasRemaining()) {
                    c.readKey()
                    when (c.fieldNumber) {
                        1 -> {
                            if (c.wireType != NoiseProto.WIRE_VARINT) throw ProtoException("chunk_id wrong wire type")
                            chunkId = c.readVarint()
                        }
                        2 -> {
                            if (c.wireType != NoiseProto.WIRE_VARINT) throw ProtoException("chunk_index wrong wire type")
                            chunkIndex = NoiseProto.decodeUint32(c.readVarint())
                        }
                        3 -> {
                            if (c.wireType != NoiseProto.WIRE_VARINT) throw ProtoException("total_chunks wrong wire type")
                            totalChunks = NoiseProto.decodeUint32(c.readVarint())
                        }
                        4 -> {
                            if (c.wireType != NoiseProto.WIRE_DELIMITED) throw ProtoException("payload wrong wire type")
                            payloadLen = c.readDelimitedLength()
                            payloadStart = c.pos - payloadLen
                        }
                        else -> c.skipField(c.wireType)
                    }
                }
                require(totalChunks in 1..MAX_TOTAL_CHUNKS) { "Invalid totalChunks" }
                require(chunkIndex in 0 until totalChunks) { "chunkIndex out of range" }
                require(payloadLen <= MAX_CHUNK_PAYLOAD) { "Noise frame payload too large" }

                val totalInt = totalChunks.toInt()
                val idxInt = chunkIndex.toInt()
                if (pending.isEmpty() && totalInt == 1) {
                    return Slice(frameBytes, payloadStart, payloadStart + payloadLen)
                }

                val now = clockMs()
                if (pending.isNotEmpty()) {
                    val it = pending.entries.iterator()
                    while (it.hasNext()) {
                        if (now - it.next().value.createdAtMs > ASSEMBLY_TTL_MS) it.remove()
                    }
                }
                if (totalInt == 1 && !pending.containsKey(chunkId)) {
                    require(pending.size < MAX_PENDING_ASSEMBLIES) { "Too many pending noise assemblies" }
                    return Slice(frameBytes, payloadStart, payloadStart + payloadLen)
                }

                val payload = if (payloadLen == 0) NoiseProto.EMPTY_BYTES else frameBytes.copyOfRange(payloadStart, payloadStart + payloadLen)
                val asm = pending.getOrPut(chunkId) {
                    require(pending.size < MAX_PENDING_ASSEMBLIES) { "Too many pending noise assemblies" }
                    Assembly(total = totalInt, createdAtMs = now)
                }
                if (asm.total != totalInt || idxInt in asm.chunks) {
                    pending.remove(chunkId)
                    throw IllegalArgumentException("Inconsistent or duplicate noise chunk")
                }
                asm.totalBytes += payload.size
                if (asm.totalBytes > MAX_ASSEMBLY_BYTES) {
                    pending.remove(chunkId)
                    throw IllegalArgumentException("Noise assembly exceeded byte budget")
                }
                asm.chunks[idxInt] = payload
                if (asm.chunks.size < asm.total) return null
                pending.remove(chunkId)
                if (asm.total == 1) {
                    val p = asm.chunks[0]!!
                    return Slice(p, 0, p.size)
                }
                val out = ByteArray(asm.totalBytes)
                var outPos = 0
                for (i in 0 until asm.total) {
                    val part = asm.chunks[i]!!
                    System.arraycopy(part, 0, out, outPos, part.size)
                    outPos += part.size
                }
                return Slice(out, 0, out.size)
            } catch (e: Exception) {
                poisoned = true
                throw e
            }
        }

        fun decode(frameBytes: ByteArray): ByteArray? {
            val slice = decodeSlice(frameBytes) ?: return null
            return if (slice.start == 0 && slice.end == slice.data.size) {
                slice.data
            } else if (slice.start == slice.end) {
                NoiseProto.EMPTY_BYTES
            } else {
                slice.data.copyOfRange(slice.start, slice.end)
            }
        }
    }
}

enum class NoiseServiceType(val code: Int) {
    DAEMON(0),
    SENTINEL(1),
    VAULT(2),
    AUTHD(3),
    GADGET(6);

    companion object {
        fun fromCode(code: Int): NoiseServiceType =
            entries.firstOrNull { it.code == code } ?: throw ProtoException("Unknown service type: $code")
    }
}

enum class NoiseResetCode(val code: Int) {
    UNSPECIFIED(0),
    CANCELLED(1),
    TIMEOUT(2),
    PROTOCOL_ERROR(3),
    REFUSED_STREAM(4),
    INTERNAL_ERROR(5),
    SERVICE_UNAVAILABLE(6);

    companion object {
        fun fromCode(code: Int): NoiseResetCode =
            entries.firstOrNull { it.code == code } ?: throw ProtoException("Unknown reset code: $code")
    }
}

data class NoiseHeader(val key: String = "", val value: String = "")

sealed class ServiceFrameValue {
    data class Request(
        val verb: String = "",
        val path: String = "",
        val headers: List<NoiseHeader> = emptyList(),
        val body: ByteArray = ByteArray(0),
        val endBody: Boolean = false,
    ) : ServiceFrameValue()

    data class Response(
        val status: Int = 0,
        val headers: List<NoiseHeader> = emptyList(),
        val body: ByteArray = ByteArray(0),
        val endBody: Boolean = false,
    ) : ServiceFrameValue()

    data class BodyChunk(
        val data: ByteArray = ByteArray(0),
        val endBody: Boolean = false,
    ) : ServiceFrameValue()

    data class Reset(
        val code: NoiseResetCode = NoiseResetCode.UNSPECIFIED,
        val reason: String = "",
    ) : ServiceFrameValue()
}

data class ServiceFrame(
    val streamId: Long = 0L,
    val value: ServiceFrameValue? = null,
)

object NoiseEnvelope {
    private fun headerSize(kBytes: ByteArray, vBytes: ByteArray): Int {
        var s = 0
        if (kBytes.isNotEmpty()) s += NoiseProto.delimitedHeaderSize(1, kBytes.size) + kBytes.size
        if (vBytes.isNotEmpty()) s += NoiseProto.delimitedHeaderSize(2, vBytes.size) + vBytes.size
        return s
    }

    private fun writeHeader(dst: ByteArray, offset: Int, kBytes: ByteArray, vBytes: ByteArray): Int {
        var pos = offset
        if (kBytes.isNotEmpty()) {
            pos = NoiseProto.writeDelimitedHeader(dst, pos, 1, kBytes.size)
            System.arraycopy(kBytes, 0, dst, pos, kBytes.size)
            pos += kBytes.size
        }
        if (vBytes.isNotEmpty()) {
            pos = NoiseProto.writeDelimitedHeader(dst, pos, 2, vBytes.size)
            System.arraycopy(vBytes, 0, dst, pos, vBytes.size)
            pos += vBytes.size
        }
        return pos
    }

    fun encodeHeader(h: NoiseHeader): ByteArray {
        val kBytes = if (h.key.isEmpty()) NoiseProto.EMPTY_BYTES else h.key.toByteArray(Charsets.UTF_8)
        val vBytes = if (h.value.isEmpty()) NoiseProto.EMPTY_BYTES else h.value.toByteArray(Charsets.UTF_8)
        val out = ByteArray(headerSize(kBytes, vBytes))
        writeHeader(out, 0, kBytes, vBytes)
        return out
    }

    internal fun decodeHeaderRange(data: ByteArray, start: Int, end: Int): NoiseHeader {
        var k = ""
        var v = ""
        val c = NoiseProto.Cursor(data, start, end)
        while (c.hasRemaining()) {
            c.readKey()
            when (c.fieldNumber) {
                1 -> {
                    if (c.wireType != NoiseProto.WIRE_DELIMITED) throw ProtoException("Header.key wrong wire")
                    k = c.readUtf8String()
                }
                2 -> {
                    if (c.wireType != NoiseProto.WIRE_DELIMITED) throw ProtoException("Header.value wrong wire")
                    v = c.readUtf8String()
                }
                else -> c.skipField(c.wireType)
            }
        }
        return NoiseHeader(k, v)
    }

    fun decodeHeader(data: ByteArray): NoiseHeader = decodeHeaderRange(data, 0, data.size)

    fun encodeRequest(req: ServiceFrameValue.Request): ByteArray {
        val verbBytes = if (req.verb.isEmpty()) NoiseProto.EMPTY_BYTES else req.verb.toByteArray(Charsets.UTF_8)
        val pathBytes = if (req.path.isEmpty()) NoiseProto.EMPTY_BYTES else req.path.toByteArray(Charsets.UTF_8)
        val hdrCount = req.headers.size
        val hdrKeys = if (hdrCount == 0) null else Array(hdrCount) { i ->
            val k = req.headers[i].key
            if (k.isEmpty()) NoiseProto.EMPTY_BYTES else k.toByteArray(Charsets.UTF_8)
        }
        val hdrVals = if (hdrCount == 0) null else Array(hdrCount) { i ->
            val v = req.headers[i].value
            if (v.isEmpty()) NoiseProto.EMPTY_BYTES else v.toByteArray(Charsets.UTF_8)
        }
        var size = 0
        if (verbBytes.isNotEmpty()) size += NoiseProto.delimitedHeaderSize(1, verbBytes.size) + verbBytes.size
        if (pathBytes.isNotEmpty()) size += NoiseProto.delimitedHeaderSize(2, pathBytes.size) + pathBytes.size
        if (hdrKeys != null && hdrVals != null) {
            for (i in 0 until hdrCount) {
                val hs = headerSize(hdrKeys[i], hdrVals[i])
                size += NoiseProto.delimitedHeaderSize(3, hs) + hs
            }
        }
        if (req.body.isNotEmpty()) size += NoiseProto.delimitedHeaderSize(4, req.body.size) + req.body.size
        if (req.endBody) size += 2
        val out = ByteArray(size)
        var pos = 0
        if (verbBytes.isNotEmpty()) {
            pos = NoiseProto.writeDelimitedHeader(out, pos, 1, verbBytes.size)
            System.arraycopy(verbBytes, 0, out, pos, verbBytes.size)
            pos += verbBytes.size
        }
        if (pathBytes.isNotEmpty()) {
            pos = NoiseProto.writeDelimitedHeader(out, pos, 2, pathBytes.size)
            System.arraycopy(pathBytes, 0, out, pos, pathBytes.size)
            pos += pathBytes.size
        }
        if (hdrKeys != null && hdrVals != null) {
            for (i in 0 until hdrCount) {
                val hs = headerSize(hdrKeys[i], hdrVals[i])
                pos = NoiseProto.writeDelimitedHeader(out, pos, 3, hs)
                pos = writeHeader(out, pos, hdrKeys[i], hdrVals[i])
            }
        }
        if (req.body.isNotEmpty()) {
            pos = NoiseProto.writeDelimitedHeader(out, pos, 4, req.body.size)
            System.arraycopy(req.body, 0, out, pos, req.body.size)
            pos += req.body.size
        }
        if (req.endBody) {
            out[pos++] = (5 shl 3).toByte()
            out[pos] = 1
        }
        return out
    }

    internal fun decodeResponseRange(data: ByteArray, start: Int, end: Int): ServiceFrameValue.Response {
        var status = 0
        var headers: ArrayList<NoiseHeader>? = null
        var body = NoiseProto.EMPTY_BYTES
        var endBody = false
        val c = NoiseProto.Cursor(data, start, end)
        while (c.hasRemaining()) {
            c.readKey()
            when (c.fieldNumber) {
                1 -> {
                    if (c.wireType != NoiseProto.WIRE_VARINT) throw ProtoException("Response.status wrong wire")
                    status = NoiseProto.decodeInt32(c.readVarint())
                }
                2 -> {
                    if (c.wireType != NoiseProto.WIRE_DELIMITED) throw ProtoException("Response.headers wrong wire")
                    val len = c.readDelimitedLength()
                    val list = headers ?: ArrayList<NoiseHeader>(4).also { headers = it }
                    list.add(decodeHeaderRange(data, c.pos - len, c.pos))
                }
                3 -> {
                    if (c.wireType != NoiseProto.WIRE_DELIMITED) throw ProtoException("Response.body wrong wire")
                    body = c.readDelimitedBytes()
                }
                4 -> {
                    if (c.wireType != NoiseProto.WIRE_VARINT) throw ProtoException("Response.endBody wrong wire")
                    endBody = c.readVarint() != 0L
                }
                else -> c.skipField(c.wireType)
            }
        }
        return ServiceFrameValue.Response(status, headers ?: emptyList(), body, endBody)
    }

    fun decodeResponse(data: ByteArray): ServiceFrameValue.Response = decodeResponseRange(data, 0, data.size)

    internal fun bodyChunkSize(chunk: ServiceFrameValue.BodyChunk): Int {
        var size = 0
        if (chunk.data.isNotEmpty()) size += NoiseProto.delimitedHeaderSize(1, chunk.data.size) + chunk.data.size
        if (chunk.endBody) size += 2
        return size
    }

    internal fun writeBodyChunk(dst: ByteArray, offset: Int, chunk: ServiceFrameValue.BodyChunk): Int {
        var pos = offset
        if (chunk.data.isNotEmpty()) {
            pos = NoiseProto.writeDelimitedHeader(dst, pos, 1, chunk.data.size)
            System.arraycopy(chunk.data, 0, dst, pos, chunk.data.size)
            pos += chunk.data.size
        }
        if (chunk.endBody) {
            dst[pos++] = (2 shl 3).toByte()
            dst[pos++] = 1
        }
        return pos
    }

    fun encodeBodyChunk(chunk: ServiceFrameValue.BodyChunk): ByteArray {
        val out = ByteArray(bodyChunkSize(chunk))
        writeBodyChunk(out, 0, chunk)
        return out
    }

    internal fun decodeBodyChunkRange(data: ByteArray, start: Int, end: Int): ServiceFrameValue.BodyChunk {
        var chunkData = NoiseProto.EMPTY_BYTES
        var endBody = false
        val c = NoiseProto.Cursor(data, start, end)
        while (c.hasRemaining()) {
            c.readKey()
            when (c.fieldNumber) {
                1 -> {
                    if (c.wireType != NoiseProto.WIRE_DELIMITED) throw ProtoException("BodyChunk.data wrong wire")
                    chunkData = c.readDelimitedBytes()
                }
                2 -> {
                    if (c.wireType != NoiseProto.WIRE_VARINT) throw ProtoException("BodyChunk.endBody wrong wire")
                    endBody = c.readVarint() != 0L
                }
                else -> c.skipField(c.wireType)
            }
        }
        return ServiceFrameValue.BodyChunk(chunkData, endBody)
    }

    fun decodeBodyChunk(data: ByteArray): ServiceFrameValue.BodyChunk = decodeBodyChunkRange(data, 0, data.size)

    fun encodeReset(reset: ServiceFrameValue.Reset): ByteArray {
        val reasonBytes = if (reset.reason.isEmpty()) NoiseProto.EMPTY_BYTES else reset.reason.toByteArray(Charsets.UTF_8)
        var size = 0
        if (reset.code != NoiseResetCode.UNSPECIFIED) size += 1 + NoiseProto.varintSize(reset.code.code.toLong())
        if (reasonBytes.isNotEmpty()) size += NoiseProto.delimitedHeaderSize(2, reasonBytes.size) + reasonBytes.size
        val out = ByteArray(size)
        var pos = 0
        if (reset.code != NoiseResetCode.UNSPECIFIED) {
            out[pos++] = (1 shl 3).toByte()
            pos = NoiseProto.writeVarint(out, pos, reset.code.code.toLong())
        }
        if (reasonBytes.isNotEmpty()) {
            pos = NoiseProto.writeDelimitedHeader(out, pos, 2, reasonBytes.size)
            System.arraycopy(reasonBytes, 0, out, pos, reasonBytes.size)
        }
        return out
    }

    internal fun decodeResetRange(data: ByteArray, start: Int, end: Int): ServiceFrameValue.Reset {
        var code = NoiseResetCode.UNSPECIFIED
        var reason = ""
        val c = NoiseProto.Cursor(data, start, end)
        while (c.hasRemaining()) {
            c.readKey()
            when (c.fieldNumber) {
                1 -> {
                    if (c.wireType != NoiseProto.WIRE_VARINT) throw ProtoException("Reset.code wrong wire")
                    code = NoiseResetCode.fromCode(NoiseProto.decodeInt32(c.readVarint()))
                }
                2 -> {
                    if (c.wireType != NoiseProto.WIRE_DELIMITED) throw ProtoException("Reset.reason wrong wire")
                    reason = c.readUtf8String()
                }
                else -> c.skipField(c.wireType)
            }
        }
        return ServiceFrameValue.Reset(code, reason)
    }

    fun decodeReset(data: ByteArray): ServiceFrameValue.Reset = decodeResetRange(data, 0, data.size)

    fun encodeServiceFrame(frame: ServiceFrame): ByteArray {
        val streamIdSize = if (frame.streamId != 0L) 1 + NoiseProto.varintSize(frame.streamId) else 0
        when (val v = frame.value) {
            null -> {
                val out = ByteArray(streamIdSize)
                if (frame.streamId != 0L) {
                    out[0] = (1 shl 3).toByte()
                    NoiseProto.writeVarint(out, 1, frame.streamId)
                }
                return out
            }
            is ServiceFrameValue.BodyChunk -> {
                val bodySize = bodyChunkSize(v)
                val out = ByteArray(streamIdSize + NoiseProto.delimitedHeaderSize(4, bodySize) + bodySize)
                var pos = 0
                if (frame.streamId != 0L) {
                    out[pos++] = (1 shl 3).toByte()
                    pos = NoiseProto.writeVarint(out, pos, frame.streamId)
                }
                pos = NoiseProto.writeDelimitedHeader(out, pos, 4, bodySize)
                writeBodyChunk(out, pos, v)
                return out
            }
            is ServiceFrameValue.Request -> {
                val inner = encodeRequest(v)
                val out = ByteArray(streamIdSize + NoiseProto.delimitedHeaderSize(2, inner.size) + inner.size)
                var pos = 0
                if (frame.streamId != 0L) {
                    out[pos++] = (1 shl 3).toByte()
                    pos = NoiseProto.writeVarint(out, pos, frame.streamId)
                }
                pos = NoiseProto.writeDelimitedHeader(out, pos, 2, inner.size)
                System.arraycopy(inner, 0, out, pos, inner.size)
                return out
            }
            is ServiceFrameValue.Reset -> {
                val inner = encodeReset(v)
                val out = ByteArray(streamIdSize + NoiseProto.delimitedHeaderSize(5, inner.size) + inner.size)
                var pos = 0
                if (frame.streamId != 0L) {
                    out[pos++] = (1 shl 3).toByte()
                    pos = NoiseProto.writeVarint(out, pos, frame.streamId)
                }
                pos = NoiseProto.writeDelimitedHeader(out, pos, 5, inner.size)
                System.arraycopy(inner, 0, out, pos, inner.size)
                return out
            }
            is ServiceFrameValue.Response -> throw ProtoException("Client never encodes Response")
        }
    }

    internal fun decodeServiceFrameRange(data: ByteArray, start: Int, end: Int): ServiceFrame {
        var streamId = 0L
        var value: ServiceFrameValue? = null
        val c = NoiseProto.Cursor(data, start, end)
        while (c.hasRemaining()) {
            c.readKey()
            when (c.fieldNumber) {
                1 -> {
                    if (c.wireType != NoiseProto.WIRE_VARINT) throw ProtoException("stream_id wrong wire")
                    streamId = c.readVarint()
                }
                2 -> throw NoiseProtocolException("Unexpected request frame from server")
                3 -> {
                    if (c.wireType != NoiseProto.WIRE_DELIMITED) throw ProtoException("response wrong wire")
                    val len = c.readDelimitedLength()
                    value = decodeResponseRange(data, c.pos - len, c.pos)
                }
                4 -> {
                    if (c.wireType != NoiseProto.WIRE_DELIMITED) throw ProtoException("body_chunk wrong wire")
                    val len = c.readDelimitedLength()
                    value = decodeBodyChunkRange(data, c.pos - len, c.pos)
                }
                5 -> {
                    if (c.wireType != NoiseProto.WIRE_DELIMITED) throw ProtoException("reset wrong wire")
                    val len = c.readDelimitedLength()
                    value = decodeResetRange(data, c.pos - len, c.pos)
                }
                else -> c.skipField(c.wireType)
            }
        }
        return ServiceFrame(streamId, value)
    }

    fun decodeServiceFrame(data: ByteArray): ServiceFrame = decodeServiceFrameRange(data, 0, data.size)

    fun encodeServiceRequest(service: NoiseServiceType, payload: ByteArray): ByteArray {
        val svcSize = if (service != NoiseServiceType.DAEMON) 1 + NoiseProto.varintSize(service.code.toLong()) else 0
        val paySize = if (payload.isNotEmpty()) NoiseProto.delimitedHeaderSize(2, payload.size) + payload.size else 0
        val out = ByteArray(svcSize + paySize)
        var pos = 0
        if (service != NoiseServiceType.DAEMON) {
            out[pos++] = (1 shl 3).toByte()
            pos = NoiseProto.writeVarint(out, pos, service.code.toLong())
        }
        if (payload.isNotEmpty()) {
            pos = NoiseProto.writeDelimitedHeader(out, pos, 2, payload.size)
            System.arraycopy(payload, 0, out, pos, payload.size)
        }
        return out
    }

    /** Fused single-allocation encoder for single-chunk BodyChunk -> ServiceFrame -> ServiceRequest -> NoiseFrame. */
    internal fun encodeSingleBodyChunkNoiseFrame(
        service: NoiseServiceType,
        streamId: Long,
        chunk: ServiceFrameValue.BodyChunk,
    ): ByteArray? {
        val bodySize = bodyChunkSize(chunk)
        val streamIdSize = if (streamId != 0L) 1 + NoiseProto.varintSize(streamId) else 0
        val frameSize = streamIdSize + NoiseProto.delimitedHeaderSize(4, bodySize) + bodySize
        val svcSize = if (service != NoiseServiceType.DAEMON) 1 + NoiseProto.varintSize(service.code.toLong()) else 0
        val reqSize = svcSize + if (frameSize > 0) NoiseProto.delimitedHeaderSize(2, frameSize) + frameSize else 0
        if (reqSize > NoiseFraming.MAX_CHUNK_PAYLOAD) return null
        val chunkId = NoiseFraming.nextChunkId()
        val noiseHdrSize = NoiseFraming.noiseFrameHeaderSize(chunkId, 0L, 1L, reqSize)
        val out = ByteArray(noiseHdrSize + reqSize)
        var pos = NoiseFraming.writeNoiseFrameHeader(out, 0, chunkId, 0L, 1L, reqSize)
        if (service != NoiseServiceType.DAEMON) {
            out[pos++] = (1 shl 3).toByte()
            pos = NoiseProto.writeVarint(out, pos, service.code.toLong())
        }
        if (frameSize > 0) {
            pos = NoiseProto.writeDelimitedHeader(out, pos, 2, frameSize)
            if (streamId != 0L) {
                out[pos++] = (1 shl 3).toByte()
                pos = NoiseProto.writeVarint(out, pos, streamId)
            }
            pos = NoiseProto.writeDelimitedHeader(out, pos, 4, bodySize)
            writeBodyChunk(out, pos, chunk)
        }
        return out
    }

    internal fun decodeServiceResponseSlice(data: ByteArray, start: Int, end: Int): NoiseFraming.Decoder.Slice {
        var payStart = 0
        var payEnd = 0
        val c = NoiseProto.Cursor(data, start, end)
        while (c.hasRemaining()) {
            c.readKey()
            if (c.fieldNumber == 1) {
                if (c.wireType != NoiseProto.WIRE_DELIMITED) throw ProtoException("ServiceResponse.payload wrong wire")
                val len = c.readDelimitedLength()
                payStart = c.pos - len
                payEnd = c.pos
            } else {
                c.skipField(c.wireType)
            }
        }
        return NoiseFraming.Decoder.Slice(data, payStart, payEnd)
    }

    fun decodeServiceResponse(data: ByteArray): ByteArray {
        val slice = decodeServiceResponseSlice(data, 0, data.size)
        return if (slice.start == slice.end) NoiseProto.EMPTY_BYTES else data.copyOfRange(slice.start, slice.end)
    }
}

object NoiseXX {
    private val PROTOCOL_NAME = "Noise_XX_25519_AESGCM_SHA256".toByteArray(Charsets.US_ASCII)
    const val DH_KEY_LEN = 32
    const val AEAD_TAG_LEN = 16
    const val MIN_MSG2_LEN = DH_KEY_LEN + (DH_KEY_LEN + AEAD_TAG_LEN) + AEAD_TAG_LEN
    const val MIN_MSG3_LEN = DH_KEY_LEN + AEAD_TAG_LEN + AEAD_TAG_LEN
    private const val MAX_SAFE_NONCE = (1L shl 53) - 1L
    private val ALL_ZEROS_32 = ByteArray(32)

    private val LOW_ORDER_POINTS = listOf(
        ByteArray(32),
        ByteArray(32).apply { this[0] = 1 },
        intArrayOf(
            0xE0, 0xEB, 0x7A, 0x7C, 0x3B, 0x41, 0xB8, 0xAE, 0x16, 0x56, 0xE3, 0xFA, 0xF1, 0x9F, 0xC4, 0x6A,
            0xDA, 0x09, 0x8D, 0xEB, 0x9C, 0x32, 0xB1, 0xFD, 0x86, 0x62, 0x05, 0x16, 0x5F, 0x49, 0xB8, 0x00,
        ).map { it.toByte() }.toByteArray(),
        intArrayOf(
            0x5F, 0x9C, 0x95, 0xBC, 0xA3, 0x50, 0x8C, 0x24, 0xB1, 0xD0, 0xB1, 0x55, 0x9C, 0x83, 0xEF, 0x5B,
            0x04, 0x44, 0x5C, 0xC4, 0x58, 0x1C, 0x8E, 0x86, 0xD8, 0x22, 0x4E, 0xDD, 0xD0, 0x9F, 0x11, 0x57,
        ).map { it.toByte() }.toByteArray(),
        ByteArray(32) { idx -> when (idx) { 0 -> 0xEC.toByte(); 31 -> 0x7F.toByte(); else -> 0xFF.toByte() } },
        ByteArray(32) { idx -> when (idx) { 0 -> 0xED.toByte(); 31 -> 0x7F.toByte(); else -> 0xFF.toByte() } },
        ByteArray(32) { idx -> when (idx) { 0 -> 0xEE.toByte(); 31 -> 0x7F.toByte(); else -> 0xFF.toByte() } },
    )

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hkdf2(chainingKey: ByteArray, ikm: ByteArray): Pair<ByteArray, ByteArray> {
        val tempKey = hmacSha256(chainingKey, ikm)
        val out1 = hmacSha256(tempKey, byteArrayOf(0x01))
        val out2 = hmacSha256(tempKey, out1 + byteArrayOf(0x02))
        return out1 to out2
    }

    data class KeyPair25519(val privateKey: ByteArray, val publicKey: ByteArray)

    fun generateKeyPair(random: SecureRandom = SecureRandom()): KeyPair25519 {
        val priv = ByteArray(32)
        X25519.generatePrivateKey(random, priv)
        val pub = ByteArray(32)
        X25519.generatePublicKey(priv, 0, pub, 0)
        return KeyPair25519(priv, pub)
    }

    fun x25519Dh(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
        if (peerPublicKey.size != DH_KEY_LEN) {
            throw NoiseProtocolException("x25519: invalid public key length")
        }
        for (low in LOW_ORDER_POINTS) {
            if (MessageDigest.isEqual(peerPublicKey, low)) {
                throw NoiseProtocolException("x25519: rejected low-order public key")
            }
        }
        val shared = ByteArray(32)
        X25519.scalarMult(privateKey, 0, peerPublicKey, 0, shared, 0)
        if (MessageDigest.isEqual(shared, ALL_ZEROS_32)) {
            throw NoiseProtocolException("x25519: DH produced all-zeros output")
        }
        return shared
    }

    class CipherState {
        private val lock = ReentrantLock()
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        private val ivBuf = ByteArray(12)
        private var key: SecretKeySpec? = null
        private var nonce = 0L
        private var poisoned = false

        private fun fillNonceIv(n: Long) {
            if (n < 0L) throw NoiseProtocolException("Nonce out of range")
            val iv = ivBuf
            iv[4] = (n ushr 56).toByte()
            iv[5] = (n ushr 48).toByte()
            iv[6] = (n ushr 40).toByte()
            iv[7] = (n ushr 32).toByte()
            iv[8] = (n ushr 24).toByte()
            iv[9] = (n ushr 16).toByte()
            iv[10] = (n ushr 8).toByte()
            iv[11] = n.toByte()
        }

        fun initializeKey(rawKey: ByteArray) = lock.withLock {
            if (poisoned) throw NoiseProtocolException("CipherState poisoned")
            if (rawKey.size != 32) throw NoiseProtocolException("AES-GCM key must be 32 bytes")
            key = SecretKeySpec(rawKey.copyOf(), "AES")
            nonce = 0L
        }

        fun encryptWithAd(ad: ByteArray, plaintext: ByteArray): ByteArray = lock.withLock {
            if (poisoned) throw NoiseProtocolException("CipherState poisoned")
            val k = key ?: return plaintext.copyOf()
            if (nonce >= MAX_SAFE_NONCE) {
                poisoned = true
                throw NoiseProtocolException("CipherState nonce exhausted")
            }
            val n = nonce++
            try {
                fillNonceIv(n)
                cipher.init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(128, ivBuf))
                if (ad.isNotEmpty()) cipher.updateAAD(ad)
                cipher.doFinal(plaintext)
            } catch (e: Exception) {
                poisoned = true
                throw NoiseProtocolException("CipherState encrypt failed", e)
            }
        }

        fun decryptWithAd(ad: ByteArray, ciphertext: ByteArray): ByteArray = lock.withLock {
            if (poisoned) throw NoiseProtocolException("CipherState poisoned")
            val k = key ?: return ciphertext.copyOf()
            if (nonce >= MAX_SAFE_NONCE) {
                poisoned = true
                throw NoiseProtocolException("CipherState nonce exhausted")
            }
            val n = nonce++
            try {
                fillNonceIv(n)
                cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, ivBuf))
                if (ad.isNotEmpty()) cipher.updateAAD(ad)
                cipher.doFinal(ciphertext)
            } catch (e: Exception) {
                poisoned = true
                throw NoiseProtocolException("CipherState decrypt failed", e)
            }
        }
    }

    private class SymmetricState {
        private var ck = ByteArray(32)
        private var h = ByteArray(32)
        private var cipher = CipherState()

        fun initialize() {
            val padded = ByteArray(32)
            System.arraycopy(PROTOCOL_NAME, 0, padded, 0, PROTOCOL_NAME.size)
            h = padded
            ck = padded.copyOf()
            mixHash(ByteArray(0))
        }

        fun mixHash(data: ByteArray) {
            val sha = MessageDigest.getInstance("SHA-256")
            sha.update(h)
            sha.update(data)
            h = sha.digest()
        }

        fun mixKey(ikm: ByteArray) {
            val (newCk, tempK) = hkdf2(ck, ikm)
            ck = newCk
            cipher = CipherState().also { it.initializeKey(tempK) }
        }

        fun encryptAndHash(plaintext: ByteArray): ByteArray {
            val ct = cipher.encryptWithAd(h, plaintext)
            mixHash(ct)
            return ct
        }

        fun decryptAndHash(ciphertext: ByteArray): ByteArray {
            val pt = cipher.decryptWithAd(h, ciphertext)
            mixHash(ciphertext)
            return pt
        }

        fun split(): Pair<CipherState, CipherState> {
            val (k1, k2) = hkdf2(ck, ByteArray(0))
            ck.fill(0)
            h.fill(0)
            return CipherState().apply { initializeKey(k1) } to CipherState().apply { initializeKey(k2) }
        }

        fun handshakeHash(): ByteArray = h.copyOf()
    }

    class Initiator {
        private val ss = SymmetricState()
        private var e: KeyPair25519? = null
        private var s: KeyPair25519? = null
        private var re: ByteArray? = null
        private var rs: ByteArray? = null
        private var phase = 0

        fun initialize() {
            check(phase == 0) { "Wrong NoiseXX phase" }
            ss.initialize()
            phase = 1
        }

        fun writeMessage1(): ByteArray {
            check(phase == 1) { "Wrong NoiseXX phase" }
            val ekp = generateKeyPair()
            e = ekp
            ss.mixHash(ekp.publicKey)
            ss.encryptAndHash(ByteArray(0))
            phase = 2
            return ekp.publicKey.copyOf()
        }

        fun readMessage2(msg: ByteArray): ByteArray {
            check(phase == 2) { "Wrong NoiseXX phase" }
            if (msg.size < MIN_MSG2_LEN) {
                phase = 6
                throw NoiseProtocolException("NoiseXX msg2 too short: ${msg.size}")
            }
            try {
                val peerE = msg.copyOfRange(0, DH_KEY_LEN)
                re = peerE
                ss.mixHash(peerE)
                val ee = x25519Dh(e!!.privateKey, peerE)
                ss.mixKey(ee)

                val peerS = ss.decryptAndHash(msg.copyOfRange(DH_KEY_LEN, DH_KEY_LEN + DH_KEY_LEN + AEAD_TAG_LEN))
                rs = peerS
                val es = x25519Dh(e!!.privateKey, peerS)
                ss.mixKey(es)

                val payload = ss.decryptAndHash(msg.copyOfRange(DH_KEY_LEN + DH_KEY_LEN + AEAD_TAG_LEN, msg.size))
                phase = 3
                return payload
            } catch (ex: Exception) {
                phase = 6
                throw ex
            }
        }

        fun writeMessage3(): ByteArray {
            check(phase == 3) { "Wrong NoiseXX phase" }
            try {
                val skp = generateKeyPair()
                s = skp
                val encS = ss.encryptAndHash(skp.publicKey)
                val se = x25519Dh(skp.privateKey, re!!)
                ss.mixKey(se)
                val encPayload = ss.encryptAndHash(ByteArray(0))
                phase = 4
                return encS + encPayload
            } catch (ex: Exception) {
                phase = 6
                throw ex
            }
        }

        internal fun handshakeHash() = ss.handshakeHash()

        fun split(): Pair<CipherState, CipherState> {
            check(phase == 4) { "Wrong NoiseXX phase" }
            phase = 5
            val res = ss.split()
            e = null
            s = null
            re = null
            rs = null
            return res
        }
    }

    class Responder(private val payload: ByteArray = ByteArray(0)) {
        private val ss = SymmetricState()
        private var e: KeyPair25519? = null
        private var s: KeyPair25519? = null
        private var re: ByteArray? = null
        private var phase = 0

        fun initialize() {
            check(phase == 0)
            ss.initialize()
            phase = 1
        }

        fun readMessage1AndWriteMessage2(msg1: ByteArray): ByteArray {
            check(phase == 1)
            if (msg1.size < DH_KEY_LEN) throw NoiseProtocolException("msg1 too short")
            val peerE = msg1.copyOfRange(0, DH_KEY_LEN)
            re = peerE
            ss.mixHash(peerE)
            ss.decryptAndHash(msg1.copyOfRange(DH_KEY_LEN, msg1.size))

            val ekp = generateKeyPair()
            e = ekp
            ss.mixHash(ekp.publicKey)
            ss.mixKey(x25519Dh(ekp.privateKey, peerE))

            val skp = generateKeyPair()
            s = skp
            val encS = ss.encryptAndHash(skp.publicKey)
            ss.mixKey(x25519Dh(skp.privateKey, peerE))
            val encPayload = ss.encryptAndHash(payload)
            phase = 3
            return ekp.publicKey + encS + encPayload
        }

        fun readMessage3(msg3: ByteArray) {
            check(phase == 3)
            if (msg3.size < MIN_MSG3_LEN) throw NoiseProtocolException("msg3 too short")
            val rs = ss.decryptAndHash(msg3.copyOfRange(0, DH_KEY_LEN + AEAD_TAG_LEN))
            ss.mixKey(x25519Dh(e!!.privateKey, rs))
            ss.decryptAndHash(msg3.copyOfRange(DH_KEY_LEN + AEAD_TAG_LEN, msg3.size))
            phase = 4
        }

        internal fun handshakeHash() = ss.handshakeHash()

        fun split(): Pair<CipherState, CipherState> {
            check(phase == 4)
            phase = 5
            val (c1, c2) = ss.split()
            return c2 to c1
        }
    }
}

class NoiseTransport(
    private val sendCipher: NoiseXX.CipherState,
    private val recvCipher: NoiseXX.CipherState,
) {
    data class EncryptedFrames(val streamId: Long, val frames: List<ByteArray>)

    private val lock = ReentrantLock()
    private val decoder = NoiseFraming.Decoder()
    private var nextStreamId = 1L
    private var dead = false
    private val emptyAd = ByteArray(0)

    fun encryptHttpRequest(
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        headers: List<NoiseHeader> = emptyList(),
    ): EncryptedFrames = sendApplicationRequest(method, path, body, service, headers, endBody = true)

    fun startStreamRequest(
        method: String,
        path: String,
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        headers: List<NoiseHeader> = emptyList(),
    ): EncryptedFrames = sendApplicationRequest(method, path, ByteArray(0), service, headers, endBody = false)

    private fun sendApplicationRequest(
        method: String,
        path: String,
        body: ByteArray,
        service: NoiseServiceType,
        headers: List<NoiseHeader>,
        endBody: Boolean,
    ): EncryptedFrames = lock.withLock {
        check(!dead) { "NoiseTransport is dead" }
        try {
            val sid = nextStreamId++
            val frame = ServiceFrame(
                streamId = sid,
                value = ServiceFrameValue.Request(method, path, headers, body, endBody),
            )
            EncryptedFrames(sid, encryptFrameLocked(service, frame))
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    fun encryptBodyChunk(
        streamId: Long,
        data: ByteArray,
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        endBody: Boolean = false,
    ): List<ByteArray> = lock.withLock {
        check(!dead) { "NoiseTransport is dead" }
        try {
            val chunk = ServiceFrameValue.BodyChunk(data, endBody)
            val single = NoiseEnvelope.encodeSingleBodyChunkNoiseFrame(service, streamId, chunk)
            if (single != null) {
                listOf(sendCipher.encryptWithAd(emptyAd, single))
            } else {
                encryptFrameLocked(service, ServiceFrame(streamId, chunk))
            }
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    fun encryptReset(
        streamId: Long,
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        reason: String = "",
        code: NoiseResetCode = NoiseResetCode.CANCELLED,
    ): List<ByteArray> = lock.withLock {
        check(!dead) { "NoiseTransport is dead" }
        try {
            val frame = ServiceFrame(streamId, ServiceFrameValue.Reset(code, reason))
            encryptFrameLocked(service, frame)
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    fun decryptFrame(ciphertext: ByteArray): ServiceFrame? = lock.withLock {
        check(!dead) { "NoiseTransport is dead" }
        try {
            val plain = recvCipher.decryptWithAd(emptyAd, ciphertext)
            val reassembled = decoder.decodeSlice(plain) ?: return null
            val payload = NoiseEnvelope.decodeServiceResponseSlice(reassembled.data, reassembled.start, reassembled.end)
            if (payload.start == payload.end) throw NoiseProtocolException("Empty ServiceResponse payload")
            NoiseEnvelope.decodeServiceFrameRange(payload.data, payload.start, payload.end)
        } catch (e: Exception) {
            dead = true
            throw e
        }
    }

    private fun encryptFrameLocked(service: NoiseServiceType, frame: ServiceFrame): List<ByteArray> {
        val frameBytes = NoiseEnvelope.encodeServiceFrame(frame)
        val reqBytes = NoiseEnvelope.encodeServiceRequest(service, frameBytes)
        val protoFrames = NoiseFraming.encodeNoiseFrames(reqBytes)
        return if (protoFrames.size == 1) {
            listOf(sendCipher.encryptWithAd(emptyAd, protoFrames[0]))
        } else {
            protoFrames.map { sendCipher.encryptWithAd(emptyAd, it) }
        }
    }
}
