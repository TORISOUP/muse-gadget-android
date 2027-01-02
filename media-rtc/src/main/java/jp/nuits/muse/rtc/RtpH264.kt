package jp.nuits.muse.rtc

import java.io.ByteArrayOutputStream

// ---------------------------------------------------------------------------
// RTP parsing, H.264 depacketization (RFC 6184), SPS parser & RTCP PLI
// Matches downloads/muse-gadget-sdk/linux/src/musegadget/rtc/rtp.py
// ---------------------------------------------------------------------------

data class RtpPacket(
    val payloadType: Int,
    val marker: Boolean,
    val seq: Int,
    val timestamp: Long,
    val ssrc: Long,
    val payload: ByteArray,
)

object RtpCodec {
    val START_CODE = byteArrayOf(0x00, 0x00, 0x00, 0x01)

    fun isRtcp(data: ByteArray): Boolean {
        if (data.size < 8) return false
        val pt = data[1].toInt() and 0xFF
        return pt in 192..223
    }

    /**
     * Inspects a decrypted (compound) RTCP packet per RFC 3550 and returns true if any
     * sub-packet is an RTCP BYE (PT = 203).
     */
    fun containsRtcpBye(plainRtcp: ByteArray): Boolean {
        var offset = 0
        while (offset + 4 <= plainRtcp.size) {
            val b0 = plainRtcp[offset].toInt() and 0xFF
            if ((b0 ushr 6) != 2) return false
            val pt = plainRtcp[offset + 1].toInt() and 0xFF
            val words = ((plainRtcp[offset + 2].toInt() and 0xFF) shl 8) or
                (plainRtcp[offset + 3].toInt() and 0xFF)
            val packetBytes = (words + 1) * 4
            if (packetBytes <= 0 || offset + packetBytes > plainRtcp.size) return false
            if (pt == 203) return true
            offset += packetBytes
        }
        return false
    }

    fun parseRtp(data: ByteArray): RtpPacket {
        if (data.size < 12) throw IllegalArgumentException("not RTP")
        val b0 = data[0].toInt() and 0xFF
        if ((b0 ushr 6) != 2) throw IllegalArgumentException("not RTP v2")
        var offset = 12 + 4 * (b0 and 0x0F)
        var end = data.size
        if (offset > end) throw IllegalArgumentException("bad RTP lengths")
        if ((b0 and 0x10) != 0) {
            if (offset + 4 > end) throw IllegalArgumentException("bad RTP extension length")
            val extWords = ((data[offset + 2].toInt() and 0xFF) shl 8) or (data[offset + 3].toInt() and 0xFF)
            offset += 4 + 4 * extWords
            if (offset > end) throw IllegalArgumentException("bad RTP extension length")
        }
        if ((b0 and 0x20) != 0) {
            val padding = data[data.size - 1].toInt() and 0xFF
            if (padding <= 0 || padding > end - offset) throw IllegalArgumentException("bad RTP padding length")
            end -= padding
        }
        val b1 = data[1].toInt() and 0xFF
        val seq = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
        val ts = (((data[4].toInt() and 0xFF) shl 24) or
            ((data[5].toInt() and 0xFF) shl 16) or
            ((data[6].toInt() and 0xFF) shl 8) or
            (data[7].toInt() and 0xFF)).toLong() and 0xFFFFFFFFL
        val ssrc = (((data[8].toInt() and 0xFF) shl 24) or
            ((data[9].toInt() and 0xFF) shl 16) or
            ((data[10].toInt() and 0xFF) shl 8) or
            (data[11].toInt() and 0xFF)).toLong() and 0xFFFFFFFFL
        return RtpPacket(
            payloadType = b1 and 0x7F,
            marker = (b1 and 0x80) != 0,
            seq = seq,
            timestamp = ts,
            ssrc = ssrc,
            payload = data.copyOfRange(offset, end),
        )
    }

    fun buildRtp(
        payloadType: Int,
        seq: Int,
        timestamp: Long,
        ssrc: Long,
        payload: ByteArray,
        marker: Boolean = false,
    ): ByteArray {
        val out = ByteArray(12 + payload.size)
        out[0] = 0x80.toByte()
        out[1] = (payloadType or (if (marker) 0x80 else 0)).toByte()
        out[2] = (seq ushr 8).toByte()
        out[3] = seq.toByte()
        out[4] = (timestamp ushr 24).toByte()
        out[5] = (timestamp ushr 16).toByte()
        out[6] = (timestamp ushr 8).toByte()
        out[7] = timestamp.toByte()
        out[8] = (ssrc ushr 24).toByte()
        out[9] = (ssrc ushr 16).toByte()
        out[10] = (ssrc ushr 8).toByte()
        out[11] = ssrc.toByte()
        System.arraycopy(payload, 0, out, 12, payload.size)
        return out
    }

    fun buildPli(senderSsrc: Long, mediaSsrc: Long): ByteArray = byteArrayOf(
        0x81.toByte(),
        206.toByte(),
        0,
        2,
        (senderSsrc ushr 24).toByte(),
        (senderSsrc ushr 16).toByte(),
        (senderSsrc ushr 8).toByte(),
        senderSsrc.toByte(),
        (mediaSsrc ushr 24).toByte(),
        (mediaSsrc ushr 16).toByte(),
        (mediaSsrc ushr 8).toByte(),
        mediaSsrc.toByte(),
    )

    fun spsDimensions(accessUnit: ByteArray): Pair<Int, Int>? {
        val nals = splitAnnexBNals(accessUnit)
        for (nal in nals) {
            if (nal.isNotEmpty() && (nal[0].toInt() and 0x1F) == 7) {
                return try {
                    parseSps(nal.copyOfRange(1, nal.size))
                } catch (_: Exception) {
                    null
                }
            }
        }
        return null
    }

    fun splitAnnexBNals(accessUnit: ByteArray): List<ByteArray> {
        val nals = ArrayList<ByteArray>()
        var nalStart = -1
        var zeros = 0
        for (i in accessUnit.indices) {
            val byte = accessUnit[i].toInt()
            if (byte == 0) {
                zeros++
                continue
            }
            // Annex B permits both 00 00 01 and 00 00 00 01 in the same access unit.
            if (byte == 1 && zeros >= 2) {
                val end = i - zeros
                if (nalStart >= 0 && nalStart < end) nals.add(accessUnit.copyOfRange(nalStart, end))
                nalStart = i + 1
            }
            zeros = 0
        }
        if (nalStart >= 0 && nalStart < accessUnit.size) {
            nals.add(accessUnit.copyOfRange(nalStart, accessUnit.size))
        }
        return nals
    }

    private class BitReader(raw: ByteArray) {
        private val data: ByteArray
        private var pos = 0

        init {
            val out = ByteArrayOutputStream(raw.size)
            var i = 0
            while (i < raw.size) {
                if (i + 2 < raw.size && raw[i] == 0.toByte() && raw[i + 1] == 0.toByte() && raw[i + 2] == 3.toByte()) {
                    out.write(0)
                    out.write(0)
                    i += 3
                } else {
                    out.write(raw[i].toInt() and 0xFF)
                    i += 1
                }
            }
            data = out.toByteArray()
        }

        fun bit(): Int {
            val byteIdx = pos ushr 3
            if (byteIdx >= data.size) throw IndexOutOfBoundsException("SPS truncated")
            val v = ((data[byteIdx].toInt() and 0xFF) ushr (7 - (pos and 7))) and 1
            pos += 1
            return v
        }

        fun bits(n: Int): Int {
            var v = 0
            repeat(n) { v = (v shl 1) or bit() }
            return v
        }

        fun ue(): Int {
            var zeros = 0
            while (bit() == 0) {
                zeros += 1
                if (zeros > 31) throw IllegalArgumentException("malformed Exp-Golomb")
            }
            return ((1 shl zeros) - 1) + bits(zeros)
        }

        fun se(): Int {
            val v = ue()
            return if ((v and 1) != 0) (v + 1) / 2 else -(v / 2)
        }
    }

    private fun parseSps(data: ByteArray): Pair<Int, Int> {
        val b = BitReader(data)
        val profile = b.bits(8)
        b.bits(16)
        b.ue()
        var chroma = 1
        if (profile in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            chroma = b.ue()
            if (chroma == 3) b.bit()
            b.ue()
            b.ue()
            b.bit()
            if (b.bit() != 0) {
                val count = if (chroma != 3) 8 else 12
                for (i in 0 until count) {
                    if (b.bit() != 0) {
                        var last = 8
                        var next = 8
                        val sz = if (i < 6) 16 else 64
                        repeat(sz) {
                            if (next != 0) {
                                next = (last + b.se() + 256) % 256
                            }
                            last = if (next != 0) next else last
                        }
                    }
                }
            }
        }
        b.ue()
        val pocType = b.ue()
        if (pocType == 0) {
            b.ue()
        } else if (pocType == 1) {
            b.bit()
            b.se()
            b.se()
            val cycle = b.ue()
            if (cycle > 255) throw IllegalArgumentException("malformed SPS")
            repeat(cycle) { b.se() }
        }
        b.ue()
        b.bit()
        val widthMbs = b.ue() + 1
        val heightUnits = b.ue() + 1
        val frameMbsOnly = b.bit()
        if (frameMbsOnly == 0) b.bit()
        b.bit()
        var width = widthMbs * 16
        var height = heightUnits * 16 * (2 - frameMbsOnly)
        if (b.bit() != 0) {
            val left = b.ue()
            val right = b.ue()
            val top = b.ue()
            val bottom = b.ue()
            val cropX = if (chroma == 1 || chroma == 2) 2 else 1
            val cropY = (if (chroma == 1) 2 else 1) * (2 - frameMbsOnly)
            width -= (left + right) * cropX
            height -= (top + bottom) * cropY
        }
        return width to height
    }
}

class H264Depacketizer {
    companion object {
        const val MAX_UNIT_BYTES = 2 * 1024 * 1024
        const val MAX_UNIT_NALS = 256
    }

    // Direct linear Annex-B assembly buffer: eliminates per-NAL ByteArray copies, FU-A BAOS
    // doublings, and final ByteArrayOutputStream reallocation (1 exact copy per complete frame).
    private var unitBuf = ByteArray(16 * 1024)
    private var unitLen = 0
    private var nalCount = 0
    private var unitHasIdr = false
    private var bytes = 0
    private var inFu = false
    private var fuStartPos = 0
    private var fuIsIdr = false
    private var expectedSeq: Int = -1
    private var hasTimestamp = false
    private var timestamp: Long = 0L
    private var broken = false
    var needsKeyframe: Boolean = true
        private set

    private fun ensureCapacity(extra: Int) {
        val needed = unitLen + extra
        if (needed <= unitBuf.size) return
        var cap = unitBuf.size
        while (cap < needed) cap = cap shl 1
        unitBuf = unitBuf.copyOf(cap)
    }

    private fun writeStartCode() {
        val p = unitLen
        unitBuf[p] = 0
        unitBuf[p + 1] = 0
        unitBuf[p + 2] = 0
        unitBuf[p + 3] = 1
        unitLen = p + 4
    }

    fun push(packet: RtpPacket): ByteArray? {
        if (packet.payload.isNotEmpty()) {
            if (hasTimestamp && packet.timestamp != timestamp) {
                drop()
                broken = false
            }
            timestamp = packet.timestamp
            hasTimestamp = true
        }
        if (expectedSeq >= 0 && packet.seq != expectedSeq) {
            drop()
        }
        expectedSeq = (packet.seq + 1) and 0xFFFF
        if (!broken) {
            consume(packet.payload)
            if (bytes > MAX_UNIT_BYTES || nalCount > MAX_UNIT_NALS) {
                drop()
            }
        }
        if (!packet.marker) return null
        hasTimestamp = false
        if (inFu) drop()

        val finishedLen = unitLen
        val finishedNals = nalCount
        val hasIdr = unitHasIdr
        val wasBroken = broken
        unitLen = 0
        nalCount = 0
        unitHasIdr = false
        bytes = 0
        inFu = false
        broken = false

        if (wasBroken || finishedNals == 0) return null
        if (hasIdr) {
            needsKeyframe = false
        }
        if (needsKeyframe) return null

        return unitBuf.copyOf(finishedLen)
    }

    private fun drop() {
        unitLen = 0
        nalCount = 0
        unitHasIdr = false
        bytes = 0
        inFu = false
        broken = true
        needsKeyframe = true
    }

    private fun consume(payload: ByteArray) {
        if (payload.isEmpty()) return
        bytes += payload.size
        if (bytes > MAX_UNIT_BYTES) {
            drop()
            return
        }
        val b0 = payload[0].toInt() and 0xFF
        val kind = b0 and 0x1F
        when {
            kind in 1..23 -> {
                if (inFu) {
                    drop()
                    return
                }
                ensureCapacity(4 + payload.size)
                writeStartCode()
                System.arraycopy(payload, 0, unitBuf, unitLen, payload.size)
                unitLen += payload.size
                nalCount++
                if (kind == 5) unitHasIdr = true
            }
            kind == 24 -> { // STAP-A
                if (inFu) {
                    drop()
                    return
                }
                var offset = 1
                if (offset == payload.size) {
                    drop()
                    return
                }
                while (offset < payload.size) {
                    if (offset + 2 > payload.size) {
                        drop()
                        return
                    }
                    val size = ((payload[offset].toInt() and 0xFF) shl 8) or (payload[offset + 1].toInt() and 0xFF)
                    offset += 2
                    if (size == 0 || offset + size > payload.size) {
                        drop()
                        return
                    }
                    ensureCapacity(4 + size)
                    writeStartCode()
                    System.arraycopy(payload, offset, unitBuf, unitLen, size)
                    unitLen += size
                    nalCount++
                    if ((payload[offset].toInt() and 0x1F) == 5) unitHasIdr = true
                    offset += size
                }
            }
            kind == 28 && payload.size >= 2 -> { // FU-A
                val b1 = payload[1].toInt() and 0xFF
                val start = (b1 and 0x80) != 0
                val end = (b1 and 0x40) != 0
                if (start) {
                    if (inFu) unitLen = fuStartPos
                    fuStartPos = unitLen
                    val nalHeader = (b0 and 0xE0) or (b1 and 0x1F)
                    fuIsIdr = (nalHeader and 0x1F) == 5
                    ensureCapacity(5 + (payload.size - 2))
                    writeStartCode()
                    unitBuf[unitLen++] = nalHeader.toByte()
                    inFu = true
                }
                if (!inFu) {
                    drop()
                    return
                }
                val fragLen = payload.size - 2
                if (fragLen > 0) {
                    ensureCapacity(fragLen)
                    System.arraycopy(payload, 2, unitBuf, unitLen, fragLen)
                    unitLen += fragLen
                }
                if (end) {
                    inFu = false
                    nalCount++
                    if (fuIsIdr) unitHasIdr = true
                }
            }
        }
    }
}
