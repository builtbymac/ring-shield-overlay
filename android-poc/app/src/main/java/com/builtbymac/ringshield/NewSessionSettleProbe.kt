package com.builtbymac.ringshield

import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/**
 * Watches a new WHEP session's frames before it goes on screen, to tell when its start-up burst
 * is over: at least [MIN_AGE_MS] since its first frame, and its last [RUN] frames arrived with no
 * gap over [MAX_GAP_MS] (Ring sends 25 fps, 40 ms apart).
 */
class NewSessionSettleProbe : VideoSink {
    val firstFrame = CompletableDeferred<Unit>()

    private val lock = Any()
    private val arrivals = LongArray(RUN + 1)
    private var count = 0
    private var firstAt = 0L

    override fun onFrame(frame: VideoFrame) {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (count == 0) firstAt = now
            arrivals[count % arrivals.size] = now
            count++
        }
        firstFrame.complete(Unit)
    }

    /** How long after its first frame the session became steady, or -1 if it isn't yet. */
    fun settledAfterMs(now: Long): Long = synchronized(lock) {
        if (count < RUN + 1 || now - firstAt < MIN_AGE_MS) return -1
        // The last frame must be recent too, or a stall after a steady run would pass.
        val newest = arrivals[(count - 1) % arrivals.size]
        if (now - newest > MAX_GAP_MS) return -1
        for (i in 1..RUN) {
            val a = arrivals[(count - 1 - i) % arrivals.size]
            val b = arrivals[(count - i) % arrivals.size]
            if (b - a > MAX_GAP_MS) return -1
        }
        now - firstAt
    }

    private companion object {
        const val RUN = 10
        const val MAX_GAP_MS = 80L
        const val MIN_AGE_MS = 1_000L
    }
}
