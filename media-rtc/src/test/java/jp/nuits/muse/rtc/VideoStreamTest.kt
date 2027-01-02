package jp.nuits.muse.rtc

import jp.nuits.muse.protocol.VoicePcmSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class VideoStreamTest {
    private val key = byteArrayOf(0, 0, 0, 1, 0x65, 2)
    private val delta = byteArrayOf(0, 0, 1, 0x41, 3)

    @Test fun skipBrokenChainAndResumeAtKeyframe() {
        val release = CountDownLatch(1)
        val busy = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val bytes = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray) {
                busy.countDown()
                check(release.await(3, TimeUnit.SECONDS))
                super.write(b)
                if (size() >= key.size + delta.size) drained.countDown()
            }
        }
        val stream = VideoStream(bytes, maxPending = 1)
        stream.writeUnit(delta, null)
        stream.writeUnit(key, null)
        assertTrue(busy.await(2, TimeUnit.SECONDS))
        stream.writeUnit(delta, null)
        stream.writeUnit(delta, null)
        assertTrue(stream.needsKeyframe)
        release.countDown()
        assertTrue(drained.await(2, TimeUnit.SECONDS))
        stream.writeUnit(delta, null)
        stream.writeUnit(key, null)
        stream.close()
        assertEquals(3L, stream.written)
        assertEquals(3L, stream.dropped)
        assertArrayEquals(key + delta + key, bytes.toByteArray())
    }

    @Test fun finishIsBoundedAndFailureIsObservable() {
        val stuck = CountDownLatch(1)
        val stream = VideoStream(object : OutputStream() {
            override fun write(b: Int) {
                stuck.await()
                throw IOException("storage full")
            }
        })
        stream.writeUnit(key, null)
        assertFalse(stream.finish(10))
        stuck.countDown()
        assertTrue(stream.finish())
        assertEquals(1L, stream.dropped)
        assertThrows(IOException::class.java) { stream.close() }
    }

    @Test fun oneBrokenSinkDoesNotStopOthers() {
        val bad = object : VideoH264Sink {
            override val needsKeyframe = false
            override fun writeUnit(accessUnit: ByteArray, size: Pair<Int, Int>?) = throw IOException()
        }
        val bytes = ByteArrayOutputStream()
        val outputs = VideoOutputs(bad, VideoStream(bytes))
        outputs.writeUnit(key, null)
        outputs.writeUnit(delta, null)
        assertEquals(listOf(bad), outputs.failed)
        outputs.close()
        assertArrayEquals(key + delta, bytes.toByteArray())
        assertThrows(IOException::class.java) { VideoOutputs(bad).writeUnit(key, null) }
    }

    private class Done : Exception()
    private fun frames(live: Boolean, gatedCount: Int, threshold: Int, vararg frames: ByteArray, onSpeech: (Boolean) -> Unit = {}): List<ByteArray> {
        val sent = mutableListOf<ByteArray>()
        val source = object : VoicePcmSource {
            val data = frames.iterator()
            override suspend fun nextFrame() = if (data.hasNext()) data.next() else null
        }
        runBlocking {
            try {
                withTimeout(2000) {
                    VideoInput(threshold).pump(source, live, { sent.size < gatedCount }, { _, speech -> onSpeech(speech) }) {
                        sent.add(it.copyOf())
                        if (sent.size == 4) throw Done()
                    }
                }
            } catch (_: Done) { }
        }
        return sent
    }

    @Test fun videoCountsQuietSpeechOnlyAfter80ms() {
        val speech = mutableListOf<Boolean>()
        // 80 ms of a voice whose pitch rises from 200 to 224 Hz.
        fun voice(frame: Int) = ByteArray(1920).also {
            java.nio.ByteBuffer.wrap(it).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                .put(ShortArray(960) { i ->
                    val t = (frame * 960 + i) / 24_000.0
                    val phase = 2.0 * Math.PI * (200.0 * t + 150.0 * t * t)
                    (1..8).sumOf { h -> 60.0 * kotlin.math.sin(h * phase) }.toInt().toShort()
                })
        }
        frames(true, 0, 0, voice(0), voice(1)) { speech.add(it) }
        assertEquals(listOf(false, false, false, true), speech)
    }

    @Test fun finitePcmDoesNotLoseASampleAndContinuesAfterEof() {
        val input = ByteArray(964) { (it * 3).toByte() }
        val expected = Pcm24To48Upsampler().feed(input)
        val packets = frames(false, 1, 0, input.copyOfRange(0, 2), input.copyOfRange(2, input.size))
        assertArrayEquals(ByteArray(1920), packets.first())
        assertArrayEquals(expected.copyOf(3840), packets[1] + packets[2])
        assertArrayEquals(ByteArray(1920), packets.last())
    }

    @Test fun videoRetainsQuietAudioAfterSentSpeech() {
        val soft = ByteArray(1920) { 1 }
        val packets = frames(true, 0, 500, ByteArray(1920) { 3 }, soft)
        assertArrayEquals(soft, packets.last())
    }

    @Test fun liveGateDiscardsInputAndThresholdReplacesQuietFrames() {
        val audio = ByteArray(1920) { 3 }
        val packets = frames(true, 1, 0, audio)
        assertArrayEquals(ByteArray(1920), packets.first())
        assertArrayEquals(audio, packets[1])
        assertTrue(frames(false, 0, 1000, audio).all { it.contentEquals(ByteArray(1920)) })
        assertThrows(IllegalArgumentException::class.java) { VideoInput(32768) }
        assertThrows(IllegalArgumentException::class.java) { frames(true, 0, 0, byteArrayOf(1)) }
    }

    @Test fun videoInputAutoGainSpeechDetectionIsInvariantToInputSplitting() {
        // 20 ms at 24 kHz = 480 samples (960 bytes).
        // First 10 ms at 5x scale (amp = 380 -> raw 76), second 10 ms at 1x scale (amp = 76 -> raw 76).
        // Overall frame RMS ~ 274; effective scale = sqrt((25 + 1) / 2) = sqrt(13) ~ 3.606.
        // Effective threshold = 120 * sqrt(13) = 433 > 274 -> neither split nor combined should false-trigger.
        fun makeHalf(amp: Int): ByteArray {
            val out = ByteArray(480) // 240 samples = 10 ms at 24 kHz
            val buf = java.nio.ByteBuffer.wrap(out).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            for (i in 0 until 240) {
                val s = (amp * kotlin.math.sin(2.0 * Math.PI * 420.0 * i / 24000.0)).toInt().toShort()
                buf.put(i, s)
            }
            return out
        }

        val firstHalf = makeHalf(380)
        val secondHalf = makeHalf(76)
        val combined20ms = firstHalf + secondHalf
        val combinedScale = kotlin.math.sqrt(13.0)

        fun runWithChunks(chunks: List<Pair<ByteArray, Double>>): Pair<List<Boolean>, Int> {
            val speech = mutableListOf<Boolean>()
            var activeCalls = 0
            val source = object : VoicePcmSource {
                private var idx = 0
                private var scale = 1.0
                override val autoGainScale get() = scale
                override suspend fun nextFrame(): ByteArray? {
                    if (idx >= chunks.size) return null
                    val (pcm, sc) = chunks[idx++]
                    scale = sc
                    return pcm
                }
            }
            runBlocking {
                var emitted = 0
                try {
                    withTimeout(2000) {
                        VideoInput(0).pump(
                            source,
                            realtime = true,
                            gated = { false },
                            level = { _, sp -> speech.add(sp) },
                            onActive = { activeCalls++ },
                        ) {
                            if (++emitted == 4) throw Done()
                        }
                    }
                } catch (_: Done) {
                }
            }
            return speech to activeCalls
        }

        val wholeChunks = List(4) { combined20ms to combinedScale }
        val splitChunks = List(4) { listOf(firstHalf to 5.0, secondHalf to 1.0) }.flatten()
        val (wholeSpeech, wholeActive) = runWithChunks(wholeChunks)
        val (splitSpeech, splitActive) = runWithChunks(splitChunks)
        assertEquals(listOf(false, false, false, false), wholeSpeech)
        assertEquals(wholeSpeech, splitSpeech)
        assertEquals(0, wholeActive)
        assertEquals(wholeActive, splitActive)
    }

    @Test fun videoPlaybackRemainsActiveWhileLastAudibleFrameIsBeingWritten() = runBlocking {
        val link = jp.nuits.muse.protocol.LinkSession(
            "localhost", "vm", "tok",
            jp.nuits.muse.protocol.DeviceDescription("gadget-112233", "Test", "1"),
        )
        val sinkH264 = object : VideoH264Sink {
            override val needsKeyframe = false
            override fun writeUnit(accessUnit: ByteArray, size: Pair<Int, Int>?) {}
        }
        val call = RealtimeVideoCall(link, "gadget-112233", sinkH264)
        val writeEntered = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val audioSink = object : jp.nuits.muse.protocol.VoicePcmSink {
            override val queueCapacityBytes = 1920 * 8
            override val queuedBytes = 0
            override fun writePcm(pcm: ByteArray): Int {
                writeEntered.countDown()
                check(releaseWrite.await(3, TimeUnit.SECONDS))
                return pcm.size
            }
            override fun flushPcm() = 0
        }
        val audible48k = ByteArray(3840) { if (it % 2 == 0) 0 else 20 } // > 300 RMS
        call.onInboundAudio48k(audible48k)

        val playJob = launch(Dispatchers.IO) {
            call.play(audioSink, live = true)
        }
        try {
            assertTrue(writeEntered.await(2, TimeUnit.SECONDS))
            // Queue is already empty while writePcm is blocked, yet isPlaybackActive must stay true.
            assertTrue(call.isPlaybackActive(jp.nuits.muse.protocol.monotonicMs()))
            releaseWrite.countDown()
        } finally {
            releaseWrite.countDown()
            playJob.cancel()
            playJob.join()
        }
    }

    @Test fun aWriteCompletingDuringTheCheckKeepsPlaybackActive() = runBlocking {
        val link = jp.nuits.muse.protocol.LinkSession(
            "localhost", "vm", "tok",
            jp.nuits.muse.protocol.DeviceDescription("gadget-112233", "Test", "1"),
        )
        val sinkH264 = object : VideoH264Sink {
            override val needsKeyframe = false
            override fun writeUnit(accessUnit: ByteArray, size: Pair<Int, Int>?) {}
        }
        val call = RealtimeVideoCall(link, "gadget-112233", sinkH264)
        // Hold the call's lock so the watchdog's check and the write's completion queue up for it.
        val lock = requireNotNull(RealtimeVideoCall::class.java.getDeclaredField("playback")
            .apply { isAccessible = true }.get(call))
        fun awaitBlocked(thread: Thread) {
            repeat(2_000) { if (thread.state != Thread.State.BLOCKED) Thread.sleep(1) }
            assertEquals(Thread.State.BLOCKED, thread.state)
        }
        repeat(20) {
            call.bargeIn()
            val now = jp.nuits.muse.protocol.monotonicMs()
            var active = false
            val check = Thread { active = call.isPlaybackActive(now) }
            val audioSink = object : jp.nuits.muse.protocol.VoicePcmSink {
                override val queueCapacityBytes = 1920 * 8
                override val queuedBytes = 0
                override fun writePcm(pcm: ByteArray): Int {
                    check.start()
                    awaitBlocked(check)
                    return pcm.size
                }
                override fun flushPcm() = 0
            }
            call.onInboundAudio48k(ByteArray(3840) { if (it % 2 == 0) 0 else 20 })
            // Fill the prebuffer so the first write still starts synchronously.
            call.onInboundAudio48k(ByteArray(7680))
            val playJob = synchronized(lock) {
                launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { call.play(audioSink, live = true) }
            }
            check.join(3_000)
            playJob.cancel()
            playJob.join()
            assertTrue(active)
        }
    }

    @Test fun aWriteThatBeganBeforeABargeInDoesNotRestorePlayback() = runBlocking {
        val link = jp.nuits.muse.protocol.LinkSession(
            "localhost", "vm", "tok",
            jp.nuits.muse.protocol.DeviceDescription("gadget-112233", "Test", "1"),
        )
        val sinkH264 = object : VideoH264Sink {
            override val needsKeyframe = false
            override fun writeUnit(accessUnit: ByteArray, size: Pair<Int, Int>?) {}
        }
        // The caller interrupts before the write reaches the device, or while its latency is read.
        for (duringWrite in listOf(true, false)) {
            val speaking = mutableListOf<Boolean>()
            val call = RealtimeVideoCall(link, "gadget-112233", sinkH264, onEvent = {
                if (it is VideoCallEvent.AudioLevel) speaking += it.speaking
            })
            val audioSink = object : jp.nuits.muse.protocol.VoicePcmSink {
                var interrupt = true
                override val queueCapacityBytes = 1920 * 8
                override var queuedBytes = 0
                override fun writePcm(pcm: ByteArray): Int {
                    if (interrupt && duringWrite) bargeIn()
                    queuedBytes += pcm.size
                    return queuedBytes
                }
                override fun flushPcm() = queuedBytes.also { queuedBytes = 0 }
                override val outputLatencyMs: Long
                    get() {
                        if (interrupt && !duringWrite) bargeIn()
                        return 0L
                    }
                private fun bargeIn() {
                    interrupt = false
                    runBlocking { call.bargeIn() }
                }
            }
            RealtimeVideoCall::class.java.getDeclaredField("sinkRef").apply { isAccessible = true }.set(call, audioSink)
            val audible48k = ByteArray(3840) { if (it % 2 == 0) 0 else 20 }
            call.onInboundAudio48k(audible48k)
            call.onInboundAudio48k(ByteArray(7680))
            val playJob = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { call.play(audioSink, live = true) }
            val label = "duringWrite=$duringWrite"
            assertFalse(label, call.isPlaybackActive(jp.nuits.muse.protocol.monotonicMs()))
            assertEquals(label, 0, audioSink.queuedBytes)
            assertEquals(label, listOf(false), speaking)
            // The next reply plays as usual.
            call.onInboundAudio48k(audible48k)
            kotlinx.coroutines.withTimeout(2_000L) { while (speaking.last() != true) kotlinx.coroutines.delay(5L) }
            assertTrue(label, call.isPlaybackActive(jp.nuits.muse.protocol.monotonicMs()))
            playJob.cancel()
            playJob.join()
        }
    }

    @Test fun speechArrivingDuringBargeInReemitsSpeakingTrue() = runBlocking {
        val link = jp.nuits.muse.protocol.LinkSession(
            "localhost", "vm", "tok",
            jp.nuits.muse.protocol.DeviceDescription("gadget-112233", "Test", "1"),
        )
        val sinkH264 = object : VideoH264Sink {
            override val needsKeyframe = false
            override fun writeUnit(accessUnit: ByteArray, size: Pair<Int, Int>?) {}
        }
        val speaking = mutableListOf<Boolean>()
        val call = RealtimeVideoCall(link, "gadget-112233", sinkH264, onEvent = {
            if (it is VideoCallEvent.AudioLevel) speaking += it.speaking
        })
        val audible48k = ByteArray(3840) { if (it % 2 == 0) 0 else 20 }
        val quiet48k = ByteArray(7680)
        var writes = 0
        val audioSink = object : jp.nuits.muse.protocol.VoicePcmSink {
            override val queueCapacityBytes = 1920 * 8
            override var queuedBytes = 0
            override fun writePcm(pcm: ByteArray): Int {
                writes++
                if (writes == 2) {
                    runBlocking { call.bargeIn() }
                    call.onInboundAudio48k(audible48k)
                }
                queuedBytes += pcm.size
                return queuedBytes
            }
            override fun flushPcm() = queuedBytes.also { queuedBytes = 0 }
        }
        RealtimeVideoCall::class.java.getDeclaredField("sinkRef").apply { isAccessible = true }.set(call, audioSink)
        call.onInboundAudio48k(audible48k)
        call.onInboundAudio48k(quiet48k)
        val playJob = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { call.play(audioSink, live = true) }
        try {
            kotlinx.coroutines.withTimeout(2_000L) {
                while (speaking.size < 3) kotlinx.coroutines.delay(5L)
            }
            assertEquals(listOf(true, false, true), speaking.take(3))
        } finally {
            playJob.cancel()
            playJob.join()
        }
    }

    @Test fun videoCallReadsInputLatencyDynamically() {
        val link = jp.nuits.muse.protocol.LinkSession(
            "localhost", "vm", "tok",
            jp.nuits.muse.protocol.DeviceDescription("gadget-112233", "Test", "1"),
        )
        val sinkH264 = object : VideoH264Sink {
            override val needsKeyframe = false
            override fun writeUnit(accessUnit: ByteArray, size: Pair<Int, Int>?) {}
        }
        var reportedLatency = 0L
        var throwOnRead = false
        val source = object : VoicePcmSource {
            override val inputLatencyMs: Long
                get() {
                    if (throwOnRead) throw IllegalStateException("unavailable")
                    return reportedLatency
                }
            override suspend fun nextFrame(): ByteArray? = null
        }
        val call = RealtimeVideoCall(link, "gadget-112233", sinkH264)
        call.bindInputLatency(source)
        assertEquals(0L, call.currentInputLatencyMs())
        reportedLatency = 180L
        assertEquals(180L, call.currentInputLatencyMs())
        reportedLatency = 5_000L
        assertEquals(jp.nuits.muse.protocol.RealtimeVoiceCall.MAX_DEVICE_LATENCY_MS, call.currentInputLatencyMs())
        throwOnRead = true
        assertEquals(0L, call.currentInputLatencyMs())
    }

    @Test fun rtpRejectsMalformedExtensionAndPaddingAndStapADropsWholeUnit() {
        // Extension header truncated (< 4 bytes) and extension body overflowing packet
        val shortExt = ByteArray(14).also { it[0] = 0x90.toByte() }
        assertThrows(IllegalArgumentException::class.java) { RtpCodec.parseRtp(shortExt) }
        val longExt = ByteArray(16).also { it[0] = 0x90.toByte(); it[15] = 2 }
        assertThrows(IllegalArgumentException::class.java) { RtpCodec.parseRtp(longExt) }
        // Padding = 0 and padding exceeding remaining payload
        val zeroPad = ByteArray(14).also { it[0] = 0xA0.toByte(); it[13] = 0 }
        assertThrows(IllegalArgumentException::class.java) { RtpCodec.parseRtp(zeroPad) }
        val bigPad = ByteArray(14).also { it[0] = 0xA0.toByte(); it[13] = 5 }
        assertThrows(IllegalArgumentException::class.java) { RtpCodec.parseRtp(bigPad) }
        // Valid extension + padding
        val valid = ByteArray(24).also {
            it[0] = 0xB0.toByte() // v2, X=1, P=1
            it[1] = 111
            it[15] = 1 // 1 word = 4 bytes extension payload -> offset = 12 + 4 + 4 = 20
            it[20] = 0x42
            it[21] = 0x43
            it[23] = 2 // 2 bytes padding -> end = 22
        }
        assertArrayEquals(byteArrayOf(0x42, 0x43), RtpCodec.parseRtp(valid).payload)

        // Malformed STAP-A must drop the entire access unit, even if a valid IDR preceded it
        fun pkt(seq: Int, marker: Boolean, payload: ByteArray) = RtpPacket(127, marker, seq, 0, 1, payload)
        val idr = byteArrayOf(0x65, 1, 2)
        val badStapCases = listOf(
            byteArrayOf(24), // empty STAP-A
            byteArrayOf(24, 0, 3, 0x65, 1, 2, 0x7F), // trailing 1 byte
            byteArrayOf(24, 0, 3, 0x65, 1, 2, 0, 0), // zero-length NAL
            byteArrayOf(24, 0, 3, 0x65, 1, 2, 0, 5, 1, 2), // truncated NAL
        )
        for (bad in badStapCases) {
            val dep = H264Depacketizer()
            assertNull(dep.push(pkt(1, false, idr)))
            assertNull(dep.push(pkt(2, true, bad)))
            assertTrue(dep.needsKeyframe)
        }
    }

    @Test fun h264TimestampChangeDiscardsUnfinishedUnitsAndIgnoresPadding() {
        fun pkt(seq: Int, ts: Long, marker: Boolean, payload: ByteArray) =
            RtpPacket(127, marker, seq, ts, 1, payload)

        // 1. Unfinished Single NAL followed by IDR at a new timestamp -> emits only the new IDR.
        run {
            val dep = H264Depacketizer()
            assertNull(dep.push(pkt(1, 100, false, byteArrayOf(0x41, 1))))
            val out = dep.push(pkt(2, 200, true, byteArrayOf(0x65, 9)))
            assertArrayEquals(RtpCodec.START_CODE + byteArrayOf(0x65, 9), out)
        }
        // 2. Unfinished FU-A followed by IDR at a new timestamp -> emits the new IDR cleanly.
        run {
            val dep = H264Depacketizer()
            assertNull(dep.push(pkt(1, 100, false, byteArrayOf(0x7C, 0x85.toByte(), 1))))
            val out = dep.push(pkt(2, 200, true, byteArrayOf(0x65, 7)))
            assertArrayEquals(RtpCodec.START_CODE + byteArrayOf(0x65, 7), out)
        }
        // 3. FU-A start and FU-A end across different timestamps must never be merged.
        run {
            val dep = H264Depacketizer()
            assertNull(dep.push(pkt(10, 100, false, byteArrayOf(0x7C, 0x85.toByte(), 0xAA.toByte()))))
            assertNull(dep.push(pkt(11, 200, true, byteArrayOf(0x7C, 0x45, 0xBB.toByte()))))
            assertTrue(dep.needsKeyframe)
        }
        // 4. Unfinished P-frame followed by P-frame at a new timestamp -> discarded and awaits keyframe;
        //    same-timestamp SPS + IDR stays in one access unit; empty padding between frames is ignored.
        run {
            val dep = H264Depacketizer()
            assertNotNull(dep.push(pkt(1, 10, true, byteArrayOf(0x65, 1))))
            assertNull(dep.push(pkt(2, 15, false, byteArrayOf()))) // padding-only packet
            assertNotNull(dep.push(pkt(3, 20, true, byteArrayOf(0x41, 2))))
            assertNull(dep.push(pkt(4, 30, false, byteArrayOf(0x41, 3))))
            assertNull(dep.push(pkt(5, 40, true, byteArrayOf(0x41, 4))))
            assertTrue(dep.needsKeyframe)
            assertNull(dep.push(pkt(6, 50, false, byteArrayOf(0x67, 0x42, 0x00, 0x1E))))
            val recovered = dep.push(pkt(7, 50, true, byteArrayOf(0x65, 5)))
            assertArrayEquals(
                RtpCodec.START_CODE + byteArrayOf(0x67, 0x42, 0x00, 0x1E) +
                    RtpCodec.START_CODE + byteArrayOf(0x65, 5),
                recovered,
            )
        }
    }

    @Test fun mediaDnsFallbackUsesAdvertisedAddressesAndFailsWithoutThem() = runBlocking {
        val offer = RtcJoin.buildJoin(threadId = null, edgeHost = "unreachable.invalid", edgePort = 9, vipType = 1, video = true)
        val noIpAnswer = JoinAnswer(serverUfrag = "srv-u", status = 0, ipv4 = "", ipv6 = "")
        val failSession = RtcMediaSession(
            offer, noIpAnswer, "unreachable.invalid", 9, {}, { _, _ -> },
            resolveHost = { throw java.net.UnknownHostException("dns down") },
        )
        val start = System.nanoTime()
        val err = runCatching { failSession.connect(this, timeoutMs = 5_000L) }.exceptionOrNull()
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        assertTrue(err is IOException)
        assertTrue("Expected fast failure without advertised IP, took ${elapsedMs}ms", elapsedMs < 3_000L)

        // When DNS fails but answer supplies 127.0.0.1, connect falls back to the advertised IP.
        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { server ->
            val connected = java.util.concurrent.atomic.AtomicBoolean(false)
            val acceptor = Thread {
                try {
                    server.soTimeout = 2_000
                    server.accept().use {
                        connected.set(true)
                    }
                } catch (_: Exception) {
                }
            }.apply { isDaemon = true; start() }
            val withIpOffer = RtcJoin.buildJoin(threadId = null, edgeHost = "unreachable.invalid", edgePort = server.localPort, vipType = 1, video = true)
            val withIpAnswer = JoinAnswer(serverUfrag = "srv-u", status = 0, ipv4 = "127.0.0.1", ipv6 = "")
            val fallbackSession = RtcMediaSession(
                withIpOffer, withIpAnswer, "unreachable.invalid", server.localPort, {}, { _, _ -> },
                udp = false, tcp = true,
                resolveHost = { throw java.net.UnknownHostException("dns down") },
            )
            runCatching { fallbackSession.connect(this, timeoutMs = 400L) }
            fallbackSession.close()
            acceptor.join(1_000L)
            assertTrue("Expected TCP fallback to advertised 127.0.0.1", connected.get())
        }
    }

    @Test fun fullDuplexLiveInputCanBeCancelledBeforeDrainingBufferedCapture() = runBlocking {
        val sent = mutableListOf<ByteArray>()
        var remaining = 8
        val source = object : jp.nuits.muse.protocol.VoicePcmSource {
            override val realtime = true
            override suspend fun nextFrame(): ByteArray? {
                if (remaining-- > 0) return ByteArray(1920)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        val input = VideoInput(threshold = 0, trackSpeech = false, halfDuplex = false)
        lateinit var task: kotlinx.coroutines.Job
        task = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            input.pump(source, realtime = true, gated = { false }, level = { _, _ -> }) { frame ->
                sent += frame
                if (sent.size == 1) launch { task.cancel() }
            }
        }
        task.join()
        assertTrue(task.isCancelled)
        assertTrue("Expected cancellation before draining 16 frames, sent=${sent.size}", sent.size in 1..15)
    }
}
