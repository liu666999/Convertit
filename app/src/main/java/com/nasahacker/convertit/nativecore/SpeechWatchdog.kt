package com.nasahacker.convertit.nativecore

/** Monotonic no-progress timer; heartbeat alone is not proof of native progress. */
internal class SpeechWatchdog(startMs: Long, private val limitMs: Long) {
    private var lastActivity = startMs
    private var processed = 0L
    fun stage(now: Long) { lastActivity = maxOf(lastActivity,now) }
    fun progress(ms: Long, now: Long) {
        if (ms > processed) { processed = ms; stage(now) }
    }
    fun idle(now: Long): Long = (now-lastActivity).coerceAtLeast(0)
    fun expired(now: Long): Boolean = limitMs > 0 && idle(now) >= limitMs
}
