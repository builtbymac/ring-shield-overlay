package com.builtbymac.ringshield

import android.content.Context
import android.opengl.GLES20
import android.os.SystemClock
import android.util.Log
import org.webrtc.GlRectDrawer
import org.webrtc.GlShader
import org.webrtc.GlUtil
import org.webrtc.RendererCommon
import org.webrtc.WatermarkInpaintDrawerFactory
import java.util.concurrent.atomic.AtomicInteger

/** The drawer every video view uses (and RenderPathWarmup, so the GPU compiles the same shaders). */
fun createVideoDrawer(context: Context, inpaintWatermarks: Boolean, smoothKeyframes: Boolean): RendererCommon.GlDrawer {
    val base = if (inpaintWatermarks) WatermarkInpaintDrawerFactory.create(context) else GlRectDrawer()
    return if (smoothKeyframes) KeyframeSmoothingDrawer(base) else base
}

/**
 * Hides the 2-second "pulse" in Ring's video.
 *
 * Ring's camera sends a keyframe every 2.0 s and encodes it much softer than the frames between:
 * fine texture drops ~25% in one frame, then the next frames rebuild it over ~0.5 s with a visible
 * shimmer. On a TV that reads as static pulsing every 2 s (measured from a screen recording on the
 * Shield, 10 Dec 2026). Nothing is lost in transit; it's how the camera encodes.
 *
 * Ring's frames only regain full detail just before the next keyframe, so this works on every
 * frame, in parts of the picture that haven't really changed:
 *  - fine detail (finer than ~3 px) is carried over from what was on screen (98% per frame), so a
 *    soft keyframe no longer wipes it; brightness and colour always come from the new frame;
 *  - for ~0.5 s after a keyframe the whole pixel is held as well (95%), then that fades out over
 *    ~1 s; this hides the blocky brightness flicker a keyframe brings.
 * Where the picture changed by more than a keyframe changes it (someone moving, a light going on)
 * the new frame is shown as decoded: "change" is (new frame - last output) blurred over the same
 * ~9x9 px binomial, largest of R, G, B; under 6 levels (of 255) is still, over 14 is moving.
 * Offline on a recording from the Shield: texture swung 3.96 levels over each 2 s before and 0.53
 * after; a textured object moving across a still scene leaves a faint trail (~3 levels on average
 * over the 30 px behind it, fading).
 *
 * Pipeline per frame, at the video's own size: [inner] draws (watermark removal) into a texture,
 * the filter blends it with the previous output into a half-float history texture, and that is
 * drawn to the screen. Keyframes are signalled by [onKeyframe] (TextureViewRenderer, from
 * DecodedKeyframes).
 */
class KeyframeSmoothingDrawer(private val inner: RendererCommon.GlDrawer) : RendererCommon.GlDrawer {

    private val keyframes = AtomicInteger()

    /** A keyframe was handed to the renderer; call from any thread. */
    fun onKeyframe() {
        keyframes.incrementAndGet()
    }

    /** Target FBO for the final output blit (0 = default screen framebuffer). GL thread only. */
    @JvmField var targetFbo: Int = 0

    // Everything below runs on the renderer's GL thread.
    private var seenKeyframes = 0
    private var framesSinceKeyframe = Int.MAX_VALUE / 2
    private var lastDrawMs = 0L

    private val fbo = IntArray(3) // 0: inner's output (RGBA8); 1, 2: history, ping-pong
    private val tex = IntArray(3)
    private var width = 0
    private var height = 0
    private var halfFloat = true
    private var targetsOk = false
    private var history = 1
    private var hasHistory = false

    private var filter: GlShader? = null
    private var locPos = -1
    private var locTexel = -1
    private var locStrength = -1
    private var locDetail = -1
    private val blit = GlRectDrawer()
    private val quad = GlUtil.createFloatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val identity = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }

    override fun drawOes(oesTextureId: Int, texMatrix: FloatArray, frameWidth: Int, frameHeight: Int, viewportX: Int, viewportY: Int, viewportWidth: Int, viewportHeight: Int) =
        draw(frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight) { x, y, w, h ->
            inner.drawOes(oesTextureId, texMatrix, frameWidth, frameHeight, x, y, w, h)
        }

    override fun drawRgb(textureId: Int, texMatrix: FloatArray, frameWidth: Int, frameHeight: Int, viewportX: Int, viewportY: Int, viewportWidth: Int, viewportHeight: Int) =
        draw(frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight) { x, y, w, h ->
            inner.drawRgb(textureId, texMatrix, frameWidth, frameHeight, x, y, w, h)
        }

    override fun drawYuv(yuvTextures: IntArray, texMatrix: FloatArray, frameWidth: Int, frameHeight: Int, viewportX: Int, viewportY: Int, viewportWidth: Int, viewportHeight: Int) =
        draw(frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight) { x, y, w, h ->
            inner.drawYuv(yuvTextures, texMatrix, frameWidth, frameHeight, x, y, w, h)
        }

    private inline fun draw(fw: Int, fh: Int, vx: Int, vy: Int, vw: Int, vh: Int, drawInner: (Int, Int, Int, Int) -> Unit) {
        if (fw <= 0 || fh <= 0 || !ensureTargets(fw, fh) || !ensureFilter()) {
            drawInner(vx, vy, vw, vh) // can't filter: draw as before
            return
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0])
        drawInner(0, 0, fw, fh)

        val now = SystemClock.elapsedRealtime()
        if (now - lastDrawMs > RESET_AFTER_MS) hasHistory = false
        lastDrawMs = now
        val k = keyframes.get()
        if (k != seenKeyframes) {
            seenKeyframes = k
            framesSinceKeyframe = 0
        } else if (framesSinceKeyframe < Int.MAX_VALUE / 2) {
            framesSinceKeyframe++
        }
        val strength = if (hasHistory) strengthAt(framesSinceKeyframe) else 0f
        val prev = history
        val next = 3 - history

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[next])
        GLES20.glViewport(0, 0, fw, fh)
        val shader = filter!!
        shader.useProgram()
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0])
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (hasHistory) tex[prev] else tex[0])
        GLES20.glUniform2f(locTexel, 1f / fw, 1f / fh)
        GLES20.glUniform1f(locStrength, strength)
        GLES20.glUniform1f(locDetail, if (hasHistory) DETAIL_STRENGTH else 0f)
        shader.setVertexAttribArray("in_pos", 2, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(locPos)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, targetFbo)
        blit.drawRgb(tex[next], identity, fw, fh, vx, vy, vw, vh)
        // Leave no program bound (see the watermark drawer: a bound program makes the next
        // frame's glClear recompile it on NVIDIA's driver).
        GLES20.glUseProgram(0)
        if (targetFbo != 0) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        }
        history = next
        hasHistory = true
    }

    /** Blend weight given to the previous output, by frames since the last keyframe. */
    private fun strengthAt(frames: Int): Float = when {
        frames < HOLD_FRAMES -> MAX_STRENGTH
        frames < HOLD_FRAMES + FADE_FRAMES -> MAX_STRENGTH * (1f - (frames - HOLD_FRAMES).toFloat() / FADE_FRAMES)
        else -> 0f
    }

    private fun ensureTargets(w: Int, h: Int): Boolean {
        if (targetsOk && w == width && h == height) return true
        releaseTargets()
        width = w
        height = h
        targetsOk = createTargets(w, h, halfFloat) || (halfFloat && run {
            Log.w(TAG, "Half-float render targets unavailable; using 8-bit")
            releaseTargets()
            halfFloat = false
            createTargets(w, h, false)
        })
        if (!targetsOk) {
            Log.e(TAG, "Couldn't create render targets ${w}x$h; keyframe smoothing off")
            releaseTargets()
        }
        hasHistory = false
        return targetsOk
    }

    private fun createTargets(w: Int, h: Int, useHalfFloat: Boolean): Boolean {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glGenTextures(3, tex, 0)
        GLES20.glGenFramebuffers(3, fbo, 0)
        for (i in 0 until 3) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[i])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val type = if (i > 0 && useHalfFloat) GL_HALF_FLOAT_OES else GLES20.GL_UNSIGNED_BYTE
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, type, null)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[i])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex[i], 0)
            val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
            if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                while (GLES20.glGetError() != GLES20.GL_NO_ERROR) { /* clear */ }
                return false
            }
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        Log.i(TAG, "Keyframe smoothing on: ${w}x$h, ${if (useHalfFloat) "half-float" else "8-bit"} history")
        return true
    }

    private fun releaseTargets() {
        if (fbo[0] != 0 || fbo[1] != 0 || fbo[2] != 0) GLES20.glDeleteFramebuffers(3, fbo, 0)
        if (tex[0] != 0 || tex[1] != 0 || tex[2] != 0) GLES20.glDeleteTextures(3, tex, 0)
        fbo.fill(0)
        tex.fill(0)
        targetsOk = false
    }

    private fun ensureFilter(): Boolean {
        if (filter != null) return true
        return runCatching {
            GlShader(VERTEX_SHADER, FRAGMENT_SHADER).also { s ->
                s.useProgram()
                GLES20.glUniform1i(s.getUniformLocation("u_cur"), 0)
                GLES20.glUniform1i(s.getUniformLocation("u_prev"), 1)
                locPos = s.getAttribLocation("in_pos")
                locTexel = s.getUniformLocation("u_texel")
                locStrength = s.getUniformLocation("u_strength")
                locDetail = s.getUniformLocation("u_detail")
                GLES20.glUseProgram(0)
                filter = s
            }
            true
        }.getOrElse {
            Log.e(TAG, "Keyframe smoothing shader failed: ${it.message}")
            false
        }
    }

    override fun release() {
        releaseTargets()
        filter?.release()
        filter = null
        blit.release()
        inner.release()
    }

    private companion object {
        const val TAG = "KeyframeSmoothing"
        const val GL_HALF_FLOAT_OES = 0x8D61

        /** Ring sends 25 fps: ~0.5 s of holding after a keyframe, then ~1 s back to the plain picture. */
        const val HOLD_FRAMES = 12
        const val FADE_FRAMES = 24
        const val MAX_STRENGTH = 0.95f
        const val DETAIL_STRENGTH = 0.98f

        /** After a gap this long (a new stream, a long stall) start over from the next frame. */
        const val RESET_AFTER_MS = 1_000L

        const val VERTEX_SHADER =
            "attribute vec2 in_pos;\n" +
            "varying highp vec2 uv;\n" +
            "void main() {\n" +
            "  uv = in_pos * 0.5 + 0.5;\n" +
            "  gl_Position = vec4(in_pos, 0.0, 1.0);\n" +
            "}\n"

        // d = new frame - last output. Its blur bd: 9x9 binomial (1 8 28 56 70 56 28 8 1)/256 per
        // axis, as 5x5 bilinear taps. d - bd is the fine-detail difference.
        const val FRAGMENT_SHADER =
            "precision highp float;\n" +
            "varying highp vec2 uv;\n" +
            "uniform sampler2D u_cur;\n" +
            "uniform sampler2D u_prev;\n" +
            "uniform vec2 u_texel;\n" +
            "uniform float u_strength;\n" +
            "uniform float u_detail;\n" +
            "vec3 dd(float x, float y) {\n" +
            "  vec2 p = uv + vec2(x, y) * u_texel;\n" +
            "  return texture2D(u_cur, p).rgb - texture2D(u_prev, p).rgb;\n" +
            "}\n" +
            "vec3 row(float y) {\n" +
            "  return 0.03515625 * (dd(-3.1111111, y) + dd(3.1111111, y))\n" +
            "       + 0.328125 * (dd(-1.3333333, y) + dd(1.3333333, y)) + 0.2734375 * dd(0.0, y);\n" +
            "}\n" +
            "void main() {\n" +
            "  vec3 cur = texture2D(u_cur, uv).rgb;\n" +
            "  vec3 prev = texture2D(u_prev, uv).rgb;\n" +
            "  if (u_detail <= 0.0) { gl_FragColor = vec4(cur, 1.0); return; }\n" +
            "  vec3 bd = 0.03515625 * (row(-3.1111111) + row(3.1111111))\n" +
            "         + 0.328125 * (row(-1.3333333) + row(1.3333333)) + 0.2734375 * row(0.0);\n" +
            "  vec3 a = abs(bd) * 255.0;\n" +
            "  float still = 1.0 - smoothstep(6.0, 14.0, max(a.r, max(a.g, a.b)));\n" +
            "  vec3 kept = cur - ((cur - prev) - bd) * (u_detail * still);\n" +
            "  gl_FragColor = vec4(clamp(mix(kept, prev, u_strength * still), 0.0, 1.0), 1.0);\n" +
            "}\n"
    }
}
