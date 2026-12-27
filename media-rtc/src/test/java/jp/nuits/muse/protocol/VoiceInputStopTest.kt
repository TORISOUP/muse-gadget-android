package jp.nuits.muse.protocol

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class VoiceInputStopTest {
    @Test fun stoppedInputDoesNotAffectTheNextCall() = runBlocking {
        val first = VoiceInputStop()
        val second = VoiceInputStop()
        val frame = byteArrayOf(1, 0)
        val source = object : VoicePcmSource {
            override suspend fun nextFrame() = frame
        }
        first.stop()
        assertNull(first.read(source))
        assertSame(frame, second.read(source))
        assertFalse(second.stopped)
    }

    @Test fun captureFailurePropagatesToTheCaller() = runBlocking {
        val failure = java.io.IOException("capture failed")
        val source = object : VoicePcmSource {
            override suspend fun nextFrame(): ByteArray? = throw failure
        }
        val gate = VoiceInputStop()
        val thrown = runCatching { gate.read(source) }.exceptionOrNull()
        assertTrue(thrown is java.io.IOException)
        assertEquals(failure.message, thrown?.message)
        assertFalse(gate.stopped)
    }

    @Test fun stopCancelsOnlyThePendingRead() = runBlocking {
        val gate = VoiceInputStop()
        val reading = CompletableDeferred<Unit>()
        var reads = 0
        val source = object : VoicePcmSource {
            override suspend fun nextFrame(): ByteArray? {
                reads++
                reading.complete(Unit)
                awaitCancellation()
            }
        }
        val frame = async { gate.read(source) }
        withTimeout(2000) {
            reading.await()
            gate.stop()
            gate.stop()
            assertNull(frame.await())
        }
        assertTrue(isActive)
        assertNull(gate.read(source))
        assertEquals(1, reads)
    }
}
