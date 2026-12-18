package com.builtbymac.ringshield

import android.content.Context
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.util.Log
import android.view.TextureView
import org.webrtc.DecodedKeyframes
import org.webrtc.EglBase
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/**
 * Lightweight TextureView-backed WebRTC VideoSink backed by [PacedVideoRenderer].
 *
 * Uses WatermarkInpaintDrawerFactory for real-time 60 fps mask-guided GPU watermark removal
 * with zero crop and < 0.4 ms/frame GPU cost on Nvidia Shield Pro, plus GPU FBO ring-buffer
 * PTS pacing so Ring's opening pre-roll bursts never collapse playback smoothness.
 */
class TextureViewRenderer(context: Context) : TextureView(context),
    TextureView.SurfaceTextureListener, VideoSink {

    private val eglRenderer = PacedVideoRenderer("RingOverlayRenderer")
    private var initialized = false
    @Volatile private var hasReceivedWebRtcFrame = false
    private var firstFrameNotified = false
    private var onFirstFrame: (() -> Unit)? = null
    private var onResolutionChanged: ((Int, Int) -> Unit)? = null

    // Frame-pacing telemetry (detects bursts, stalls, or out-of-order PTS even when avg fps = 25)
    private var lastFrameWallNs: Long = 0L
    private var lastFramePtsNs: Long = Long.MIN_VALUE
    private var lastSwapWallNs: Long = 0L
    private val wallDtsMs = FloatArray(100)
    private val ptsDtsMs = FloatArray(100)
    private val swapDtsMs = FloatArray(100)
    private var wallDtCount = 0
    private var swapDtCount = 0
    private var ptsBackwardsCount = 0
    private var keyframeCount = 0
    private var smoother: KeyframeSmoothingDrawer? = null

    /** elapsedRealtime() of the last frame handed to this sink; 0 until the first frame. */
    @Volatile var lastFrameMonoMs: Long = 0L
        private set

    // Arrival times of the most recent frames, for frameCountSince() (written on the frame thread).
    private val recentFrameMs = LongArray(RECENT_FRAMES)
    private var recentFrameNext = 0
    private val recentLock = Any()

    /** Number of frames received at or after [sinceMonoMs] (elapsedRealtime), up to the last 64. */
    fun frameCountSince(sinceMonoMs: Long): Int = synchronized(recentLock) {
        recentFrameMs.count { it != 0L && it >= sinceMonoMs }
    }

    init {
        surfaceTextureListener = this
        // Opaque TextureView skips per-frame alpha compositing over playing YouTube/HDR video
        isOpaque = true
    }

    fun init(
        eglContext: EglBase.Context,
        inpaintWatermarks: Boolean = true,
        smoothKeyframes: Boolean = true,
        playoutBufferMs: Int = 440,
        onFirstFrame: () -> Unit,
        onResolutionChanged: ((Int, Int) -> Unit)? = null,
    ) {
        if (initialized) return
        initialized = true
        hasReceivedWebRtcFrame = false
        firstFrameNotified = false
        lastFrameWallNs = 0L
        lastFrameMonoMs = 0L
        synchronized(recentLock) {
            recentFrameMs.fill(0L)
            recentFrameNext = 0
        }
        lastFramePtsNs = Long.MIN_VALUE
        lastSwapWallNs = 0L
        wallDtCount = 0
        swapDtCount = 0
        ptsBackwardsCount = 0
        keyframeCount = 0
        this.onFirstFrame = onFirstFrame
        this.onResolutionChanged = onResolutionChanged

        if (inpaintWatermarks) Log.i(TAG, "Using WatermarkInpaintDrawer (mask-guided 4-dir GPU watermark eraser ON)")
        val drawer = createVideoDrawer(context, inpaintWatermarks, smoothKeyframes)
        smoother = drawer as? KeyframeSmoothingDrawer
        eglRenderer.init(eglContext, drawer, playoutBufferMs)
        if (isAvailable && surfaceTexture != null) {
            eglRenderer.createEglSurface(surfaceTexture!!)
            eglRenderer.clearImage(0f, 0f, 0f, 1f)
        }
    }

    /** The frames now come from another WHEP session: smooth the change and bridge PTS epoch cleanly. */
    fun onStreamSwitched() {
        eglRenderer.onStreamSwitched()
    }

    override fun onFrame(frame: VideoFrame) {
        val nowNs = SystemClock.elapsedRealtimeNanos()
        if (!hasReceivedWebRtcFrame) {
            hasReceivedWebRtcFrame = true
            val w = frame.rotatedWidth
            val h = frame.rotatedHeight
            val firstMsg = "First WebRTC video frame received (${w}x${h}, rot=${frame.rotation})"
            Log.i(TAG, firstMsg)
            SessionDiagLog.log(TAG, firstMsg)
            onResolutionChanged?.invoke(w, h)
        } else if (lastFrameWallNs != 0L) {
            val wallDt = (nowNs - lastFrameWallNs) / 1_000_000f
            val ptsDt = (frame.timestampNs - lastFramePtsNs) / 1_000_000f
            if (ptsDt < 0f) ptsBackwardsCount++
            if (wallDt >= GAP_LOG_MS) {
                // pts close to wall: the camera sent no frames in between. pts ~40 ms: the frame
                // was due but arrived late (network, jitter buffer too thin, or the Shield).
                val gapMsg = "FRAME_GAP wall=%.0f pts=%.0f".format(wallDt, ptsDt)
                Log.i(TAG, gapMsg)
                SessionDiagLog.log(TAG, gapMsg)
            }
            if (wallDt >= STALL_LOG_MS) {
                Log.w(TAG, "VIDEO_STALL no frame for %.0f ms".format(wallDt))
            }
            if (wallDtCount < wallDtsMs.size) {
                wallDtsMs[wallDtCount] = wallDt
                ptsDtsMs[wallDtCount] = ptsDt
                wallDtCount++
            }
            if (wallDtCount >= wallDtsMs.size) {
                logPacingSummary()
            }
        }
        lastFrameWallNs = nowNs
        lastFrameMonoMs = nowNs / 1_000_000L
        synchronized(recentLock) {
            recentFrameMs[recentFrameNext] = lastFrameMonoMs
            recentFrameNext = (recentFrameNext + 1) % RECENT_FRAMES
        }
        lastFramePtsNs = frame.timestampNs
        if (DecodedKeyframes.consume(frame.buffer)) {
            keyframeCount++
            smoother?.onKeyframe()
        }
        eglRenderer.onFrame(frame)
    }

    private fun logPacingSummary() {
        val n = wallDtCount
        if (n <= 0) return
        val wSorted = wallDtsMs.copyOf(n).apply { sort() }
        val pSorted = ptsDtsMs.copyOf(n).apply { sort() }
        val bursts = wSorted.count { it < 12f }
        val stalls = wSorted.count { it > 75f }
        val sn = swapDtCount
        val swapStr = if (sn > 0) {
            val sSorted = swapDtsMs.copyOf(sn).apply { sort() }
            val sBursts = sSorted.count { it < 12f }
            val sStalls = sSorted.count { it > 75f }
            "swapDt(min/p50/p95/max)=%.1f/%.1f/%.1f/%.1fms(b=%d,s=%d)".format(
                sSorted.first(),
                sSorted[sn / 2],
                sSorted[(sn * 95 / 100).coerceAtMost(sn - 1)],
                sSorted.last(),
                sBursts,
                sStalls,
            )
        } else {
            "swapDt=none"
        }
        Log.i(
            TAG,
            "FRAME_PACING n=%d wallDt(min/p50/p95/max)=%.1f/%.1f/%.1f/%.1fms(b=%d,s=%d) ptsBack=%d ptsDt(min/p50/max)=%.1f/%.1f/%.1fms keyframes=%d %s".format(
                n,
                wSorted.first(),
                wSorted[n / 2],
                wSorted[(n * 95 / 100).coerceAtMost(n - 1)],
                wSorted.last(),
                bursts,
                stalls,
                ptsBackwardsCount,
                pSorted.first(),
                pSorted[n / 2],
                pSorted.last(),
                keyframeCount,
                swapStr,
            )
        )
        wallDtCount = 0
        swapDtCount = 0
        ptsBackwardsCount = 0
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        if (initialized) {
            eglRenderer.createEglSurface(surface)
            eglRenderer.clearImage(0f, 0f, 0f, 1f)
            if (height > 0) {
                eglRenderer.setLayoutAspectRatio(width.toFloat() / height.toFloat())
            }
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        if (initialized && height > 0) {
            eglRenderer.setLayoutAspectRatio(width.toFloat() / height.toFloat())
        }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        if (initialized) {
            eglRenderer.releaseEglSurface { /* surface released cleanly before texture destruction */ }
        }
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        if (hasReceivedWebRtcFrame && eglRenderer.hasPresentedVideoFrame) {
            val nowNs = SystemClock.elapsedRealtimeNanos()
            if (lastSwapWallNs != 0L && swapDtCount < swapDtsMs.size) {
                swapDtsMs[swapDtCount++] = (nowNs - lastSwapWallNs) / 1_000_000f
            }
            lastSwapWallNs = nowNs
            if (!firstFrameNotified) {
                firstFrameNotified = true
                Log.i(TAG, "First WebRTC video frame swapped to SurfaceTexture")
                onFirstFrame?.invoke()
            }
        }
    }

    fun release() {
        if (!initialized) return
        initialized = false
        onFirstFrame = null
        onResolutionChanged = null
        eglRenderer.release()
    }

    companion object {
        private const val TAG = "TextureViewRenderer"
        private const val STALL_LOG_MS = 400f
        private const val GAP_LOG_MS = 100f
        private const val RECENT_FRAMES = 64
    }
}
