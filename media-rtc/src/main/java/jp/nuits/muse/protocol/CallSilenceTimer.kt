package jp.nuits.muse.protocol

/** Positive idle limits in milliseconds. */
data class CallSilenceConfig(
    val initialTimeoutMs: Long = 7_000L,
    val normalTimeoutMs: Long = 15_000L,
    val questionTimeoutMs: Long = 30_000L,
) {
    init { require(initialTimeoutMs > 0 && normalTimeoutMs > 0 && questionTimeoutMs > 0) }
}

/** One timer per call. Only the watchdog publishes countdown changes. */
class CallSilenceTimer(
    private val config: CallSilenceConfig,
    private val isBusy: () -> Boolean,
    private val onCountdown: (Int) -> Unit,
) {
    constructor(onCountdown: (Int) -> Unit) : this(CallSilenceConfig(), { false }, onCountdown)
    constructor(config: CallSilenceConfig, onCountdown: (Int) -> Unit) : this(config, { false }, onCountdown)
    constructor(isBusy: () -> Boolean, onCountdown: (Int) -> Unit) : this(CallSilenceConfig(), isBusy, onCountdown)

    private enum class Phase { INITIAL, NORMAL, QUESTION }
    private var phase = Phase.INITIAL
    private val timeoutMs get() = when (phase) {
        Phase.INITIAL -> config.initialTimeoutMs
        Phase.NORMAL -> config.normalTimeoutMs
        Phase.QUESTION -> config.questionTimeoutMs
    }
    private var sinceMs: Long? = null
    private var displayed = 0

    @Synchronized
    fun speech() {
        phase = Phase.NORMAL
        sinceMs = null
    }

    @Synchronized
    fun reply(text: String) {
        val end = text.trimEnd { it.isWhitespace() || it in "。.!！…」』）”" }
        phase = if (end.endsWith('?') || end.endsWith('？') || end.endsWith("ですか") ||
            end.endsWith("ますか") || end.endsWith("しょうか")) Phase.QUESTION else Phase.NORMAL
        sinceMs = null
    }

    @Synchronized
    fun expired(busy: Boolean, nowMs: Long = System.nanoTime() / 1_000_000): Boolean {
        val active = busy || isBusy()
        if (active) {
            sinceMs = null
            if (phase == Phase.INITIAL) phase = Phase.NORMAL
        } else if (sinceMs == null) {
            sinceMs = nowMs
        }
        val remaining = timeoutMs - (nowMs - (sinceMs ?: nowMs))
        val seconds = if (!active && remaining in 1..5_000L) ((remaining + 999) / 1000).toInt() else 0
        if (seconds != displayed && remaining > 0) {
            displayed = seconds
            onCountdown(seconds)
        }
        return remaining <= 0
    }
}
