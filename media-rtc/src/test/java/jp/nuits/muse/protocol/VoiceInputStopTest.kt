package jp.nuits.muse.protocol

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class VoiceInputStopTest {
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
