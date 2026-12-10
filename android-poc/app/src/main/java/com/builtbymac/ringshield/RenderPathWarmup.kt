package com.builtbymac.ringshield

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoFrame
import org.webrtc.WatermarkInpaintDrawerFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Pushes one black 720p H.264 frame through the real video path once, offscreen, when the
 * service starts: hardware decoder -> SurfaceTextureHelper -> EglRenderer -> watermark drawer.
 *
 * NVIDIA's GL driver compiles the watermark shader for the exact decoder image it samples. With a
 * cold shader cache (the first stream after the app starts or is updated: Android clears the cache
 * on update) that compile took ~1.5 s, and doing it on Ring's first frame made the decoder drop
 * every frame meanwhile, so the doorbell video froze ~1.4 s after its first frame. The compiled
 * shader is then reused by every later overlay in the process. Measured on the Shield, 10 Dec 2026.
 *
 * The frame (res/raw/warmup_black_720p.h264) must match Ring's stream: Constrained Baseline,
 * 1280x720, BT.709 limited range. A frame without those colour flags compiles a different variant
 * and leaves ~0.8 s for Ring's first frame. Regenerate with:
 *   ffmpeg -f lavfi -i color=c=black:s=1280x720:r=25 -frames:v 1 -c:v libx264 -profile:v baseline
 *     -level 3.1 -pix_fmt yuv420p -x264-params colorprim=bt709:transfer=bt709:colormatrix=bt709:range=tv
 *     -bsf:v h264_mp4toannexb -f h264 warmup_black_720p.h264
 */
object RenderPathWarmup {
    private const val TAG = "RenderPathWarmup"
    private const val W = 1280
    private const val H = 720

    /** Blocking; call on a background thread. */
    fun run(context: Context, rootEglContext: EglBase.Context, watermarkDrawer: Boolean) {
        val startMs = SystemClock.elapsedRealtime()
        val callbackThread = HandlerThread("warmup-callbacks").apply { start() }
        val callbacks = Handler(callbackThread.looper)
        val target = SurfaceTexture(false).apply { setDefaultBufferSize(W, H) }
        val drawn = CountDownLatch(1)
        target.setOnFrameAvailableListener({ drawn.countDown() }, callbacks)

        val renderer = EglRenderer("RenderPathWarmup")
        var result: String
        try {
            val drawer = if (watermarkDrawer) WatermarkInpaintDrawerFactory.create(context) else GlRectDrawer()
            renderer.init(rootEglContext, EglBase.CONFIG_PLAIN, drawer)
            renderer.createEglSurface(target)
            result = feedBlackFrame(context, rootEglContext) { renderer.onFrame(it) }
            if (result == "ok" && !drawn.await(6, TimeUnit.SECONDS)) result = "not drawn in time"
        } catch (t: Throwable) {
            result = "failed: ${t.message}"
        } finally {
            runCatching {
                val released = CountDownLatch(1)
                renderer.releaseEglSurface { released.countDown() }
                released.await(2, TimeUnit.SECONDS)
            }
            runCatching { renderer.release() }
            runCatching { target.release() }
            callbackThread.quitSafely()
        }
        Log.i(TAG, "Video path warm-up $result in ${SystemClock.elapsedRealtime() - startMs} ms")
    }

    /**
     * Decodes the bundled black frame with the hardware decoder into a SurfaceTextureHelper, the
     * way WebRTC's decoder does, and hands the texture frame to [sink]. Returns "ok" or why not.
     */
    private fun feedBlackFrame(context: Context, rootEglContext: EglBase.Context, sink: (VideoFrame) -> Unit): String {
        var helper: SurfaceTextureHelper? = null
        var decoderSurface: Surface? = null
        var codec: MediaCodec? = null
        return try {
            helper = SurfaceTextureHelper.create("warmup-decoder-texture", rootEglContext)
                ?: return "no SurfaceTextureHelper"
            helper.setTextureSize(W, H)
            val delivered = CountDownLatch(1)
            helper.startListening { frame ->
                sink(frame)
                delivered.countDown()
            }
            decoderSurface = Surface(helper.surfaceTexture)
            codec = decodeOneFrame(context, decoderSurface)
            when {
                codec == null -> "no decoder output"
                !delivered.await(2, TimeUnit.SECONDS) -> "no texture frame"
                else -> "ok"
            }
        } catch (t: Throwable) {
            "failed: ${t.message}"
        } finally {
            runCatching { helper?.stopListening() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { decoderSurface?.release() }
            runCatching { helper?.dispose() }
        }
    }

    /** Decodes the bundled keyframe onto [surface]; returns the codec (caller releases) or null. */
    private fun decodeOneFrame(context: Context, surface: Surface): MediaCodec? {
        val bytes = context.resources.openRawResource(R.raw.warmup_black_720p).use { it.readBytes() }
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, W, H), surface, null, 0)
            codec.start()
            val inIndex = codec.dequeueInputBuffer(500_000L)
            if (inIndex < 0) {
                codec.release()
                return null
            }
            codec.getInputBuffer(inIndex)!!.apply { clear(); put(bytes) }
            codec.queueInputBuffer(inIndex, 0, bytes.size, 0L, 0)
            val eosIndex = codec.dequeueInputBuffer(500_000L)
            if (eosIndex >= 0) codec.queueInputBuffer(eosIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            val info = MediaCodec.BufferInfo()
            val deadline = SystemClock.elapsedRealtime() + 1_500L
            while (SystemClock.elapsedRealtime() < deadline) {
                val outIndex = codec.dequeueOutputBuffer(info, 50_000L)
                if (outIndex < 0) continue
                val eosOnly = info.size == 0 && (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                codec.releaseOutputBuffer(outIndex, !eosOnly)
                if (eosOnly) break
                return codec
            }
        } catch (t: Throwable) {
            runCatching { codec.release() }
            throw t
        }
        runCatching { codec.stop() }
        codec.release()
        return null
    }
}
