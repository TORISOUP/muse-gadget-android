package jp.nuits.muse.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select

/** Cancel only a pending read. Cancelling the input worker itself would end the call. */
internal class VoiceInputStop {
    private val signal = CompletableDeferred<Unit>()
    val stopped get() = signal.isCompleted
    fun stop() { signal.complete(Unit) }

    suspend fun read(source: VoicePcmSource): ByteArray? = coroutineScope {
        if (stopped) return@coroutineScope null
        val read = async(start = CoroutineStart.UNDISPATCHED) { source.nextFrame() }
        select<ByteArray?> {
            signal.onAwait { read.cancel(); null }
            read.onAwait { it }
        }
    }
}
