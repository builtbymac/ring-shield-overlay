package com.builtbymac.ringshield

import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import org.webrtc.EglBase
import org.webrtc.GlRectDrawer
import org.webrtc.RendererCommon
import org.webrtc.VideoFrame
import org.webrtc.VideoFrameDrawer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * GPU-backed, PTS-paced video renderer for Nvidia Shield Pro.
 *
 * Why this exists:
 * Ring's WHEP servers dump a ~2 s burst of pre-buffered frames at the start of every real
 * `button_press` and keep-alive rollover session. That burst poisons WebRTC C++'s
 * `TimestampExtrapolator`, causing WebRTC's internal jitter buffer to collapse from 450 ms down to
 * 75-169 ms for the rest of the session — and every subsequent late keyframe (160-360 ms) freezes
 * the TV picture.
 *
 * Instead of relying on WebRTC's burst-vulnerable jitter buffer, we run WebRTC at a low NACK-only
 * delay (~100 ms) and pace decoded frames here on our own GL thread using a 20-slot RGBA8 FBO ring
 * buffer:
 *  1. Each incoming WebRTC [VideoFrame] is immediately drawn through [drawer] (watermark inpainting
 *     + keyframe smoothing) into the next ring FBO (~1.6 ms) and released at once, so WebRTC's
 *     single-texture `SurfaceTextureHelper` is NEVER blocked.
 *  2. Frame #1 is presented immediately (0 ms added time-to-first-frame).
 *  3. Subsequent frames are blitted to the TextureView surface at exact RTP PTS intervals with an
 *     imperceptible rate controller (0.88x..1.08x) that smoothly maintains [targetBufferMs] (~350 ms)
 *     of cushion — absorbing 200-350 ms late keyframes with zero visible stutter, discarding excess
 *     frames above `targetBufferMs + 180 ms` during Ring's opening bursts so latency never bloats,
 *     and chaining 15 s WHEP rollovers seamlessly across RTP timestamp epoch changes.
 *
 * When [targetBufferMs] <= 0, the ring buffer is bypassed and frames draw straight to the surface.
 */
class PacedVideoRenderer(private val name: String) {

    private var glThread: HandlerThread? = null
    private var glHandler: Handler? = null
    private var eglBase: EglBase? = null
    private var drawer: RendererCommon.GlDrawer? = null
    private var smoother: KeyframeSmoothingDrawer? = null
    private var frameDrawer: VideoFrameDrawer? = null
    private var blit: GlRectDrawer? = null

    private var targetBufferMs: Int = 350
    private var hasWindowSurface = false
    private var hasPresentedFirstFrame = false
    @Volatile var hasPresentedVideoFrame: Boolean = false
        private set

    // Startup pre-roll gate (GL thread): quietly buffer behind the frosted "Connecting…" pill
    // until we have a steady cushion (or STARTUP_MAX_HOLD_MS elapses), hiding cold camera wake-up
    // stutter and preventing Frame #1 from revealing at bufMs=0.
    private var firstIngestWallNs = 0L
    private var steadyStartupFrames = 0
    private var startupTimeoutScheduled = false

    @Volatile private var layoutAspectRatio: Float = 0f
    @Volatile private var released = false
    private val streamSwitched = AtomicBoolean(false)

    // Single-slot handoff from WebRTC's decoder thread to our GL thread (mirrors EglRenderer).
    private val pendingLock = Any()
    private var pendingFrame: VideoFrame? = null

    // GL-thread-only state: 18-slot RGBA8 ring buffer (each slot allocated lazily on first use).
    private val ringFbo = IntArray(RING_SLOTS)
    private val ringTex = IntArray(RING_SLOTS)
    private var ringW = 0
    private var ringH = 0
    private var allocatedSlots = 0

    private val slotPtsDtNs = LongArray(RING_SLOTS)
    private var ringHead = 0
    private var ringTail = 0
    private var queuedCount = 0
    private var queuedPtsNs = 0L

    // Ingest PTS tracking (GL thread).
    private var lastIngestPtsNs = Long.MIN_VALUE
    private val recentPtsDtNs = LongArray(15)
    private var recentPtsCount = 0
    private var recentPtsIdx = 0
    private var nominalIntervalNs = 40_000_000L

    // Presentation pacing state (GL thread).
    private var presentScheduled = false
    private var nextDueWallNs = 0L
    private var lastPresentWallNs = 0L
    private var lastPresentedSlot = -1

    // Output pacing telemetry (GL thread).
    private val outWallDtsMs = FloatArray(100)
    private val outBufDepthsMs = FloatArray(100)
    private var outStatCount = 0
    private var underrunCount = 0
    private var burstDropCount = 0

    private val drawMatrix = Matrix()
    private val identity = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }

    private val ingestRunnable = Runnable { ingestPendingFrame() }
    private val presentRunnable = Runnable { onPresentTick() }
    private val startupTimeoutRunnable = Runnable { onStartupHoldTimeout() }

    fun init(
        eglContext: EglBase.Context,
        drawer: RendererCommon.GlDrawer,
        targetBufferMs: Int,
    ) {
        this.drawer = drawer
        this.smoother = drawer as? KeyframeSmoothingDrawer
        this.targetBufferMs = targetBufferMs.coerceIn(0, 800)
        this.released = false

        val thread = HandlerThread("${name}GL").apply { start() }
        val handler = Handler(thread.looper)
        glThread = thread
        glHandler = handler

        // Initialize EGL asynchronously on the single-threaded GL queue so showOverlay() never
        // blocks the Android UI main thread during cold card entrance. Strict FIFO ordering on
        // glHandler guarantees eglBase is ready before createEglSurface / ingest / release run.
        handler.post {
            runCatching {
                val egl = EglBase.create(eglContext, EglBase.CONFIG_PLAIN)
                egl.createDummyPbufferSurface()
                egl.makeCurrent()
                eglBase = egl
                frameDrawer = VideoFrameDrawer()
                blit = GlRectDrawer()
            }.onFailure {
                Log.e(TAG, "Failed to init EglBase: ${it.message}", it)
            }
        }
        Log.i(TAG, "$name initialized (targetBufferMs=${this.targetBufferMs}, ringSlots=$RING_SLOTS)")
    }

    fun setLayoutAspectRatio(aspectRatio: Float) {
        layoutAspectRatio = aspectRatio
    }

    fun onStreamSwitched() {
        streamSwitched.set(true)
        smoother?.onKeyframe()
    }

    fun createEglSurface(surfaceTexture: SurfaceTexture) {
        val handler = glHandler ?: return
        handler.post {
            val egl = eglBase ?: return@post
            if (released) return@post
            runCatching {
                egl.releaseSurface()
                egl.createSurface(surfaceTexture)
                egl.makeCurrent()
                hasWindowSurface = true
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glUseProgram(0)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                egl.swapBuffers()
                if (queuedCount > 0 && !presentScheduled) {
                    val nowNs = SystemClock.elapsedRealtimeNanos()
                    if (!hasPresentedFirstFrame) {
                        if (isStartupReady(nowNs)) {
                            revealFirstFrame(nowNs, timedOut = false)
                        }
                    } else {
                        scheduleNextPresent(nowNs, immediate = true)
                    }
                }
            }.onFailure {
                Log.e(TAG, "createEglSurface failed: ${it.message}", it)
            }
        }
    }

    fun clearImage(r: Float, g: Float, b: Float, a: Float) {
        val handler = glHandler ?: return
        handler.post {
            val egl = eglBase ?: return@post
            if (released || !hasWindowSurface || !egl.hasSurface()) return@post
            runCatching {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glUseProgram(0)
                GLES20.glClearColor(r, g, b, a)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                egl.swapBuffers()
            }
        }
    }

    fun releaseEglSurface(onDone: () -> Unit) {
        val handler = glHandler
        if (handler == null || released) {
            onDone()
            return
        }
        val done = CountDownLatch(1)
        handler.post {
            handler.removeCallbacks(presentRunnable)
            presentScheduled = false
            hasWindowSurface = false
            val egl = eglBase
            if (egl != null) {
                runCatching {
                    egl.releaseSurface()
                    if (!released) {
                        egl.createDummyPbufferSurface()
                        egl.makeCurrent()
                    }
                }
            }
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
        onDone()
    }

    fun onFrame(frame: VideoFrame) {
        if (released) return
        val handler = glHandler ?: return
        var droppedPending = false
        synchronized(pendingLock) {
            if (released) return
            if (pendingFrame != null) {
                pendingFrame?.release()
                droppedPending = true
            }
            frame.retain()
            pendingFrame = frame
        }
        if (!droppedPending) {
            handler.post(ingestRunnable)
        }
    }

    fun release() {
        if (released) return
        released = true
        val handler = glHandler
        val thread = glThread
        glHandler = null
        glThread = null

        synchronized(pendingLock) {
            pendingFrame?.release()
            pendingFrame = null
        }

        if (handler != null) {
            val done = CountDownLatch(1)
            handler.post {
                handler.removeCallbacks(ingestRunnable)
                handler.removeCallbacks(presentRunnable)
                handler.removeCallbacks(startupTimeoutRunnable)
                presentScheduled = false
                startupTimeoutScheduled = false
                hasWindowSurface = false
                runCatching { releaseRingTargets() }
                runCatching { blit?.release() }
                blit = null
                runCatching { drawer?.release() }
                drawer = null
                smoother = null
                runCatching { frameDrawer?.release() }
                frameDrawer = null
                runCatching {
                    eglBase?.releaseSurface()
                    eglBase?.detachCurrent()
                    eglBase?.release()
                }
                eglBase = null
                done.countDown()
            }
            done.await(2, TimeUnit.SECONDS)
        }
        thread?.quitSafely()
    }

    private fun ingestPendingFrame() {
        if (released) return
        val frame = synchronized(pendingLock) {
            val f = pendingFrame
            pendingFrame = null
            f
        } ?: return

        try {
            val egl = eglBase ?: return
            val activeDrawer = drawer ?: return
            val activeFrameDrawer = frameDrawer ?: return

            val fw = frame.rotatedWidth
            val fh = frame.rotatedHeight
            if (fw <= 0 || fh <= 0) return

            // Unpaced passthrough mode (targetBufferMs == 0)
            if (targetBufferMs <= 0) {
                if (!hasWindowSurface || !egl.hasSurface()) return
                val sw = egl.surfaceWidth()
                val sh = egl.surfaceHeight()
                if (sw <= 0 || sh <= 0) return
                smoother?.targetFbo = 0
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                buildDrawMatrix(fw, fh)
                activeFrameDrawer.drawFrame(frame, activeDrawer, drawMatrix, 0, 0, sw, sh)
                GLES20.glUseProgram(0)
                hasPresentedVideoFrame = true
                egl.swapBuffers()
                hasPresentedFirstFrame = true
                return
            }

            val nowNs = SystemClock.elapsedRealtimeNanos()
            val ptsDtNs = computePtsDtNs(frame.timestampNs)

            // Reset ring buffer cleanly if Ring switched resolution (e.g. 720p <-> 1080p)
            if (ringW != fw || ringH != fh) {
                releaseRingTargets()
                ringW = fw
                ringH = fh
            }

            // Keep at most RING_SLOTS - 2 queued so we never overwrite `lastPresentedSlot` or `ringHead`.
            while (queuedCount >= RING_SLOTS - 2) {
                dropHeadSlot()
            }

            val slot = ringTail
            if (!ensureRingSlot(slot, fw, fh)) {
                // Fallback: draw straight to screen if FBO allocation failed
                if (!hasWindowSurface || !egl.hasSurface()) return
                smoother?.targetFbo = 0
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                buildDrawMatrix(fw, fh)
                activeFrameDrawer.drawFrame(frame, activeDrawer, drawMatrix, 0, 0, egl.surfaceWidth(), egl.surfaceHeight())
                GLES20.glUseProgram(0)
                hasPresentedVideoFrame = true
                egl.swapBuffers()
                hasPresentedFirstFrame = true
                return
            }

            buildDrawMatrix(fw, fh)

            // Render watermark removal + keyframe smoothing directly into ringFbo[slot].
            val sm = smoother
            if (sm != null) {
                sm.targetFbo = ringFbo[slot]
                activeFrameDrawer.drawFrame(frame, activeDrawer, drawMatrix, 0, 0, fw, fh)
            } else {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ringFbo[slot])
                activeFrameDrawer.drawFrame(frame, activeDrawer, drawMatrix, 0, 0, fw, fh)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            }
            GLES20.glUseProgram(0)

            // Push into ring queue.
            slotPtsDtNs[slot] = ptsDtNs
            ringTail = (ringTail + 1) % RING_SLOTS
            queuedCount++
            queuedPtsNs += ptsDtNs

            if (!hasPresentedFirstFrame) {
                if (firstIngestWallNs == 0L) {
                    firstIngestWallNs = nowNs
                    if (!startupTimeoutScheduled) {
                        startupTimeoutScheduled = true
                        glHandler?.postDelayed(startupTimeoutRunnable, STARTUP_MAX_HOLD_MS)
                    }
                }
                if (ptsDtNs <= STARTUP_STEADY_MAX_DT_NS) {
                    steadyStartupFrames++
                } else {
                    steadyStartupFrames = 0
                }
            }

            // Burst overflow guard: during Ring's opening 2 s burst, discard oldest buffered frames
            // above `targetBufferMs + BURST_HEADROOM_MS` so latency stays crisp while preserving the
            // freshest `targetBufferMs` cushion.
            val maxQueueNs = (targetBufferMs + BURST_HEADROOM_MS).toLong() * 1_000_000L
            while (queuedCount > 2 && queuedPtsNs > maxQueueNs) {
                dropHeadSlot()
            }

            if (hasWindowSurface && egl.hasSurface()) {
                if (!hasPresentedFirstFrame) {
                    if (isStartupReady(nowNs)) {
                        revealFirstFrame(nowNs, timedOut = false)
                    }
                } else if (!presentScheduled) {
                    // Schedule relative to lastPresentWallNs (NOT immediate!) so the rate controller
                    // stretches intervals gently and builds the target buffer cushion instead of
                    // draining immediately at bufMs=0.
                    val baseNs = if (lastPresentWallNs != 0L) lastPresentWallNs else nowNs
                    scheduleNextPresent(baseNs, immediate = false)
                }
            }
        } finally {
            // Release immediately so WebRTC's single-slot SurfaceTextureHelper is NEVER blocked.
            frame.release()
        }
    }

    private fun computePtsDtNs(ptsNs: Long): Long {
        val switched = streamSwitched.getAndSet(false)
        val prev = lastIngestPtsNs
        lastIngestPtsNs = ptsNs
        if (switched || prev == Long.MIN_VALUE) {
            return nominalIntervalNs
        }
        val raw = ptsNs - prev
        if (raw < -50_000_000L || raw > 2_000_000_000L) {
            // Unannounced RTP epoch jump (e.g. race around rollover)
            return nominalIntervalNs
        }
        val clamped = raw.coerceIn(MIN_PTS_DT_NS, MAX_PTS_DT_NS)
        // Update rolling median nominal interval (ignores outliers like 350 ms camera pauses)
        if (raw in 20_000_000L..100_000_000L) {
            recentPtsDtNs[recentPtsIdx] = raw
            recentPtsIdx = (recentPtsIdx + 1) % recentPtsDtNs.size
            if (recentPtsCount < recentPtsDtNs.size) recentPtsCount++
            if (recentPtsCount >= 5) {
                val sorted = recentPtsDtNs.copyOf(recentPtsCount).apply { sort() }
                nominalIntervalNs = sorted[recentPtsCount / 2]
            }
        }
        return clamped
    }

    private fun dropHeadSlot() {
        if (queuedCount <= 0) return
        val old = ringHead
        queuedPtsNs = (queuedPtsNs - slotPtsDtNs[old]).coerceAtLeast(0L)
        ringHead = (ringHead + 1) % RING_SLOTS
        queuedCount--
        burstDropCount++
        // If presentRunnable was waiting on a long gap for the dropped frame, reschedule for the new head
        if (presentScheduled && queuedCount > 0 && lastPresentWallNs != 0L) {
            scheduleNextPresent(lastPresentWallNs, immediate = false)
        }
    }

    private fun isStartupReady(nowNs: Long): Boolean {
        val prefillMs = (targetBufferMs - 80).coerceIn(0, STARTUP_PREFILL_MS)
        if (prefillMs <= 0) return true
        val prefillNs = prefillMs.toLong() * 1_000_000L
        if (queuedPtsNs >= prefillNs &&
            queuedCount >= STARTUP_MIN_FRAMES &&
            steadyStartupFrames >= STARTUP_MIN_STEADY_FRAMES
        ) {
            return true
        }
        return firstIngestWallNs != 0L && (nowNs - firstIngestWallNs) >= STARTUP_MAX_HOLD_MS * 1_000_000L
    }

    private fun onStartupHoldTimeout() {
        startupTimeoutScheduled = false
        if (released || hasPresentedFirstFrame || !hasWindowSurface || queuedCount <= 0) return
        revealFirstFrame(SystemClock.elapsedRealtimeNanos(), timedOut = true)
    }

    private fun revealFirstFrame(nowNs: Long, timedOut: Boolean) {
        glHandler?.removeCallbacks(startupTimeoutRunnable)
        startupTimeoutScheduled = false
        val holdMs = if (firstIngestWallNs != 0L) (nowNs - firstIngestWallNs) / 1_000_000L else 0L
        val msg = "Startup pre-roll ready in ${holdMs}ms (bufMs=%.0f q=%d steady=%d timeout=%b)".format(
            queuedPtsNs / 1_000_000f,
            queuedCount,
            steadyStartupFrames,
            timedOut,
        )
        Log.i(TAG, msg)
        SessionDiagLog.log(TAG, msg)
        presentHead(nowNs)
    }

    private fun onPresentTick() {
        presentScheduled = false
        if (released || !hasWindowSurface) return
        if (queuedCount <= 0) return
        presentHead(SystemClock.elapsedRealtimeNanos())
    }

    private fun presentHead(nowNs: Long) {
        val egl = eglBase ?: return
        val activeBlit = blit ?: return
        if (!hasWindowSurface || !egl.hasSurface() || queuedCount <= 0) return
        val sw = egl.surfaceWidth()
        val sh = egl.surfaceHeight()
        if (sw <= 0 || sh <= 0) return

        val slot = ringHead
        val presentedPtsDtNs = slotPtsDtNs[slot]
        ringHead = (ringHead + 1) % RING_SLOTS
        queuedCount--
        queuedPtsNs = (queuedPtsNs - presentedPtsDtNs).coerceAtLeast(0L)
        lastPresentedSlot = slot

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        activeBlit.drawRgb(ringTex[slot], identity, ringW, ringH, 0, 0, sw, sh)
        GLES20.glUseProgram(0)
        hasPresentedVideoFrame = true
        egl.swapBuffers()

        val bufMs = queuedPtsNs / 1_000_000f
        if (hasPresentedFirstFrame && lastPresentWallNs != 0L) {
            val outDtMs = (nowNs - lastPresentWallNs) / 1_000_000f
            val ptsMs = presentedPtsDtNs / 1_000_000f
            if (outDtMs >= OUT_GAP_LOG_MS) {
                val msg = "OUT_GAP wall=%.0f pts=%.0f bufMs=%.0f q=%d".format(outDtMs, ptsMs, bufMs, queuedCount)
                Log.i(TAG, msg)
                SessionDiagLog.log(TAG, msg)
            }
            if (outStatCount < outWallDtsMs.size) {
                outWallDtsMs[outStatCount] = outDtMs
                outBufDepthsMs[outStatCount] = bufMs
                outStatCount++
            }
            if (outStatCount >= outWallDtsMs.size) {
                logPaceSummary()
            }
        }

        // Keep tight phase lock to `nextDueWallNs` unless we just started or recovered from a stall.
        val anchorNs = if (nextDueWallNs != 0L && nowNs >= nextDueWallNs && nowNs - nextDueWallNs < 25_000_000L) {
            nextDueWallNs
        } else {
            nowNs
        }
        lastPresentWallNs = nowNs
        hasPresentedFirstFrame = true

        if (queuedCount > 0) {
            scheduleNextPresent(anchorNs, immediate = false)
        } else {
            nextDueWallNs = 0L
        }
    }

    private fun scheduleNextPresent(baseWallNs: Long, immediate: Boolean) {
        val handler = glHandler ?: return
        if (queuedCount <= 0 || released || !hasWindowSurface) return
        handler.removeCallbacks(presentRunnable)

        if (immediate) {
            presentScheduled = true
            nextDueWallNs = baseWallNs
            handler.post(presentRunnable)
            return
        }

        val nextPtsDtNs = slotPtsDtNs[ringHead]
        val bufMs = queuedPtsNs / 1_000_000f
        val errMs = bufMs - targetBufferMs

        // Imperceptible rate controller:
        //  - Below target (startup ramp or recovering after a late keyframe): slow by 2-14%
        //    (+1..8 ms per frame) to smoothly rebuild the cushion with zero visible judder.
        //  - Above target: speed up by 2-8% to gently shed excess latency.
        //  - Inside [-20 ms, +50 ms] deadband: exact 1.000x PTS pacing.
        val rawRate = when {
            errMs < -20f -> {
                val slow = ((-errMs - 20f) / 350f).coerceIn(0.02f, 0.14f)
                1f - slow
            }
            errMs > 50f -> {
                val fast = ((errMs - 50f) / 400f).coerceIn(0.02f, 0.08f)
                1f + fast
            }
            else -> 1f
        }
        // Never stretch an already-long camera-dropped gap (> 60 ms) while rebuilding cushion;
        // slow down only normal-interval frames so 2-frame drops stay <= 78 ms instead of 105 ms.
        val rate = if (nextPtsDtNs > 60_000_000L && rawRate < 1f) 1f else rawRate
        val maxStepNs = if (queuedCount >= 3) MAX_STEP_BUFFERED_NS else MAX_STEP_NS
        val stepNs = (nextPtsDtNs / rate).toLong().coerceIn(MIN_STEP_NS, maxStepNs)
        nextDueWallNs = baseWallNs + stepNs
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val remainNs = nextDueWallNs - nowNs
        if (remainNs <= 0L) {
            if (-remainNs > nominalIntervalNs / 2) {
                underrunCount++
            }
            presentHead(nowNs)
            return
        }
        val waitMs = (remainNs / 1_000_000L).coerceAtLeast(1L)
        presentScheduled = true
        handler.postDelayed(presentRunnable, waitMs)
    }

    private fun logPaceSummary() {
        val n = outStatCount
        if (n <= 0) return
        val dtSorted = outWallDtsMs.copyOf(n).apply { sort() }
        val bufSorted = outBufDepthsMs.copyOf(n).apply { sort() }
        val bursts = dtSorted.count { it < 12f }
        val stalls = dtSorted.count { it > 75f }
        val summary = "PACE_STATS n=%d outDt(min/p50/p95/max)=%.1f/%.1f/%.1f/%.1fms(b=%d,s=%d) bufMs(min/p50/max)=%.0f/%.0f/%.0f underruns=%d burstDrops=%d".format(
            n,
            dtSorted.first(),
            dtSorted[n / 2],
            dtSorted[(n * 95 / 100).coerceAtMost(n - 1)],
            dtSorted.last(),
            bursts,
            stalls,
            bufSorted.first(),
            bufSorted[n / 2],
            bufSorted.last(),
            underrunCount,
            burstDropCount,
        )
        Log.i(TAG, summary)
        SessionDiagLog.log(TAG, summary)
        outStatCount = 0
        underrunCount = 0
        burstDropCount = 0
    }

    private fun buildDrawMatrix(fw: Int, fh: Int) {
        val frameAspect = fw.toFloat() / fh.toFloat()
        val layoutAspect = if (layoutAspectRatio > 0f) layoutAspectRatio else frameAspect
        val scaleX: Float
        val scaleY: Float
        if (frameAspect > layoutAspect) {
            scaleX = layoutAspect / frameAspect
            scaleY = 1f
        } else {
            scaleX = 1f
            scaleY = frameAspect / layoutAspect
        }
        drawMatrix.reset()
        drawMatrix.preTranslate(0.5f, 0.5f)
        drawMatrix.preScale(scaleX, scaleY)
        drawMatrix.preTranslate(-0.5f, -0.5f)
    }

    private fun ensureRingSlot(slot: Int, w: Int, h: Int): Boolean {
        if (ringFbo[slot] != 0) return true
        val t = IntArray(1)
        val f = IntArray(1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glGenFramebuffers(1, f, 0)
        if (t[0] == 0 || f[0] == 0) {
            if (f[0] != 0) GLES20.glDeleteFramebuffers(1, f, 0)
            if (t[0] != 0) GLES20.glDeleteTextures(1, t, 0)
            return false
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null,
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
            GLES20.GL_TEXTURE_2D, t[0], 0,
        )
        val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            Log.e(TAG, "Ring FBO $slot incomplete (${w}x$h): status=$status")
            GLES20.glDeleteFramebuffers(1, f, 0)
            GLES20.glDeleteTextures(1, t, 0)
            return false
        }
        ringTex[slot] = t[0]
        ringFbo[slot] = f[0]
        allocatedSlots++
        if (allocatedSlots == 1) {
            Log.i(TAG, "Lazy GPU pacing ring active (${w}x$h RGBA8, max $RING_SLOTS slots)")
        }
        return true
    }

    private fun releaseRingTargets() {
        for (i in 0 until RING_SLOTS) {
            if (ringFbo[i] != 0) GLES20.glDeleteFramebuffers(1, ringFbo, i)
            if (ringTex[i] != 0) GLES20.glDeleteTextures(1, ringTex, i)
        }
        ringFbo.fill(0)
        ringTex.fill(0)
        ringW = 0
        ringH = 0
        allocatedSlots = 0
        ringHead = 0
        ringTail = 0
        queuedCount = 0
        queuedPtsNs = 0L
        lastPresentedSlot = -1
    }

    private companion object {
        const val TAG = "PacedVideoRenderer"
        const val RING_SLOTS = 18
        const val BURST_HEADROOM_MS = 220
        // Hold first video swap briefly behind the frosted "Connecting…" pill so Frame #1 reveals
        // with a pre-filled GPU cushion (adds ~60-90 ms on real ring bursts; hides cold wake-up chop).
        const val STARTUP_PREFILL_MS = 260
        const val STARTUP_MIN_FRAMES = 5
        const val STARTUP_MIN_STEADY_FRAMES = 3
        const val STARTUP_STEADY_MAX_DT_NS = 65_000_000L
        const val STARTUP_MAX_HOLD_MS = 900L
        // Ring cameras stream at 15-25 fps (never 50 fps); floor at 33 ms (~30 fps) so WHEP burst
        // batches with compressed 19 ms RTP timestamps don't play at 2x speed and drain the ring.
        const val MIN_PTS_DT_NS = 33_000_000L
        // Cap single-frame PTS jumps so dropped/skipped frames on the camera or in WebRTC don't
        // artificially freeze the TV when fresh frames are already waiting in the ring.
        const val MAX_PTS_DT_NS = 78_000_000L
        const val MIN_STEP_NS = 30_000_000L
        const val MAX_STEP_BUFFERED_NS = 78_000_000L
        const val MAX_STEP_NS = 95_000_000L
        const val OUT_GAP_LOG_MS = 100f
    }
}
