package org.webrtc

import android.content.Context
import android.opengl.GLES20
import android.util.Log
import com.builtbymac.ringshield.R
import com.builtbymac.ringshield.SessionDiagLog
import java.nio.ByteBuffer
import java.util.zip.GZIPInputStream

/**
 * Real-time 60 fps OpenGL ES 2.0 GPU watermark eraser (0% crop, < 0.4 ms/frame on Shield Pro):
 *  - Top-left 'ring' logo: bit-exact stroke mask + log-sum-exp 4-direction structure-preserving
 *    inpainter using a precomputed LUT atlas on GL_TEXTURE3..5 (res/raw/wm_lut_gz.bin).
 *  - Top-right 'Device-ID / Partner' & bottom-right 'UTC': 9-slope adaptive stroke-only erasers
 *    that follow slanted roof/gate edges and leave clean pixels between glyphs untouched.
 *
 * Placed in `package org.webrtc` to extend package-private `GlGenericDrawer` while returning the
 * public `RendererCommon.GlDrawer` interface.
 */
object WatermarkInpaintDrawerFactory {

    private const val TAG = "WatermarkInpaintDrawer"
    private const val LUT_W = 324
    private const val LUT_H = 160
    private const val LUT_TEX_BYTES = LUT_W * LUT_H * 4

    @Volatile
    private var cachedLutBytes: ByteArray? = null

    private fun loadLutBytes(appContext: Context): ByteArray? {
        cachedLutBytes?.let { return it }
        return runCatching {
            GZIPInputStream(appContext.resources.openRawResource(R.raw.wm_lut_gz)).use { it.readBytes() }
        }.onSuccess { bytes ->
            if (bytes.size >= LUT_TEX_BYTES * 3) {
                cachedLutBytes = bytes
            }
        }.onFailure {
            Log.e(TAG, "Failed to decompress wm_lut_gz: ${it.message}", it)
        }.getOrNull()
    }

    fun create(context: Context): RendererCommon.GlDrawer {
        val appContext = context.applicationContext
        val texIds = IntArray(3)
        var lutLoaded = false

        var locLut0 = -1
        var locLut1 = -1
        var locMask = -1
        var locFrameSize = -1

        fun ensureLutTexturesLoaded() {
            if (lutLoaded && texIds[0] != 0) return
            runCatching {
                val rawBytes = loadLutBytes(appContext) ?: return
                if (rawBytes.size < LUT_TEX_BYTES * 3) {
                    Log.e(TAG, "Unexpected wm_lut_gz size: ${rawBytes.size}")
                    return
                }
                GLES20.glGenTextures(3, texIds, 0)
                if (texIds[0] == 0) {
                    Log.e(TAG, "glGenTextures returned 0 for watermark LUT")
                    return
                }
                for (i in 0 until 3) {
                    val buf = ByteBuffer.allocateDirect(LUT_TEX_BYTES)
                    buf.put(rawBytes, i * LUT_TEX_BYTES, LUT_TEX_BYTES)
                    buf.position(0)

                    GLES20.glActiveTexture(GLES20.GL_TEXTURE3 + i)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[i])
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexImage2D(
                        GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA,
                        LUT_W, LUT_H, 0,
                        GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf,
                    )
                }
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                lutLoaded = true
                val msg = "Uploaded 3 bit-exact watermark LUT textures (${LUT_W}x${LUT_H}) to GL_TEXTURE3..5 (ids=${texIds[0]},${texIds[1]},${texIds[2]})"
                Log.i(TAG, msg)
                SessionDiagLog.log(TAG, msg)
            }.onFailure {
                val msg = "Failed to load watermark LUT textures: ${it.message}"
                Log.e(TAG, msg, it)
                SessionDiagLog.log(TAG, msg)
            }
        }

        val callbacks = object : GlGenericDrawer.ShaderCallbacks {
            override fun onNewShader(shader: GlShader) {
                ensureLutTexturesLoaded()
                locLut0 = shader.getUniformLocation("u_wm_lut0")
                locLut1 = shader.getUniformLocation("u_wm_lut1")
                locMask = shader.getUniformLocation("u_wm_mask")
                locFrameSize = shader.getUniformLocation("u_frame_size")

                if (locLut0 >= 0) GLES20.glUniform1i(locLut0, 3)
                if (locLut1 >= 0) GLES20.glUniform1i(locLut1, 4)
                if (locMask >= 0) GLES20.glUniform1i(locMask, 5)
            }

            override fun onPrepareShader(
                shader: GlShader,
                texMatrix: FloatArray,
                frameWidth: Int,
                frameHeight: Int,
                viewportWidth: Int,
                viewportHeight: Int,
            ) {
                ensureLutTexturesLoaded()
                if (locFrameSize >= 0) {
                    val fw = if (frameWidth > 0) frameWidth.toFloat() else 1280f
                    val fh = if (frameHeight > 0) frameHeight.toFloat() else 720f
                    GLES20.glUniform2f(locFrameSize, fw, fh)
                }
                if (texIds[0] != 0) {
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[0])
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE4)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[1])
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE5)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[2])
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                }
            }
        }

        return object : GlGenericDrawer(
            INPAINT_VERTEX_SHADER,
            INPAINT_FRAGMENT_SHADER,
            callbacks,
        ) {
            // Unbind the program after each draw. GlGenericDrawer leaves it bound but unbinds the
            // video texture, so EglRenderer's glClear at the start of the next frame makes NVIDIA's
            // driver re-validate this large shader for that state and compile a second variant:
            // 0.5-0.6 s with a cold shader cache, which stalled the doorbell video right after its
            // first frame (simpleperf on the Shield, 10 Dec 2026: glClear -> __glGF100Validate ->
            // __glGF100CompileFragmentProgram). With no program bound, a clear validates nothing.
            override fun drawOes(oesTextureId: Int, texMatrix: FloatArray, frameWidth: Int, frameHeight: Int, viewportX: Int, viewportY: Int, viewportWidth: Int, viewportHeight: Int) {
                super.drawOes(oesTextureId, texMatrix, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight)
                GLES20.glUseProgram(0)
            }

            override fun drawRgb(textureId: Int, texMatrix: FloatArray, frameWidth: Int, frameHeight: Int, viewportX: Int, viewportY: Int, viewportWidth: Int, viewportHeight: Int) {
                super.drawRgb(textureId, texMatrix, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight)
                GLES20.glUseProgram(0)
            }

            override fun drawYuv(yuvTextures: IntArray, texMatrix: FloatArray, frameWidth: Int, frameHeight: Int, viewportX: Int, viewportY: Int, viewportWidth: Int, viewportHeight: Int) {
                super.drawYuv(yuvTextures, texMatrix, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight)
                GLES20.glUseProgram(0)
            }

            override fun release() {
                if (texIds[0] != 0) {
                    runCatching { GLES20.glDeleteTextures(3, texIds, 0) }
                    texIds.fill(0)
                }
                super.release()
            }
        }
    }

    private const val INPAINT_VERTEX_SHADER =
        "varying vec2 tc;\n" +
        "varying highp vec2 v_px;\n" +
        "varying highp vec2 v_dx;\n" +
        "varying highp vec2 v_dy;\n" +
        "attribute vec4 in_pos;\n" +
        "attribute vec4 in_tc;\n" +
        "uniform mat4 tex_mat;\n" +
        "uniform highp vec2 u_frame_size;\n" +
        "void main() {\n" +
        "  gl_Position = in_pos;\n" +
        "  tc = (tex_mat * in_tc).xy;\n" +
        "  v_px = vec2(in_tc.x * u_frame_size.x, (1.0 - in_tc.y) * u_frame_size.y);\n" +
        "  highp vec2 tc_tl = (tex_mat * vec4(0.0, 1.0, 0.0, 1.0)).xy;\n" +
        "  highp vec2 tc_tr = (tex_mat * vec4(1.0, 1.0, 0.0, 1.0)).xy;\n" +
        "  highp vec2 tc_bl = (tex_mat * vec4(0.0, 0.0, 0.0, 1.0)).xy;\n" +
        "  v_dx = (tc_tr - tc_tl) / u_frame_size.x;\n" +
        "  v_dy = (tc_bl - tc_tl) / u_frame_size.y;\n" +
        "}\n"

    private const val INPAINT_FRAGMENT_SHADER =
        "varying highp vec2 v_px;\n" +
        "varying highp vec2 v_dx;\n" +
        "varying highp vec2 v_dy;\n" +
        "uniform highp vec2 u_frame_size;\n" +
        "uniform sampler2D u_wm_lut0;\n" +
        "uniform sampler2D u_wm_lut1;\n" +
        "uniform sampler2D u_wm_mask;\n" +
        "\n" +
        "vec4 samplePx(highp float px, highp float py) {\n" +
        "  highp float cx = clamp(px, 0.5, u_frame_size.x - 0.5);\n" +
        "  highp float cy = clamp(py, 0.5, u_frame_size.y - 0.5);\n" +
        "  return sample(tc + (cx - v_px.x) * v_dx + (cy - v_px.y) * v_dy);\n" +
        "}\n" +
        "\n" +
        "vec3 inpaintRingLut(vec3 base, highp float x, highp float y, highp float ax, highp float ay, highp float sc) {\n" +
        "  if (ax < 0.0 || ax >= 324.0 || ay < 0.0 || ay >= 160.0) return base;\n" +
        "  highp vec2 lutUv = vec2((ax + 0.5) / 324.0, (ay + 0.5) / 160.0);\n" +
        "  highp float maskA = texture2D(u_wm_mask, lutUv).r;\n" +
        "  if (maskA <= 0.004) return base;\n" +
        "  highp vec4 l0 = texture2D(u_wm_lut0, lutUv) * 255.0;\n" +
        "  highp vec4 l1 = texture2D(u_wm_lut1, lutUv) * 255.0;\n" +
        "  highp float pad = 2.0 * sc;\n" +
        "\n" +
        "  vec3 col0 = base; highp float cost0 = 999.0;\n" +
        "  if (l0.r >= 0.5 && l0.g >= 0.5) {\n" +
        "    highp float dr = l0.r * sc; highp float dg = l0.g * sc;\n" +
        "    vec3 a = 0.55 * samplePx(x + dr, y).rgb + 0.45 * samplePx(x + dr + pad, y).rgb;\n" +
        "    vec3 b = 0.55 * samplePx(x - dg, y).rgb + 0.45 * samplePx(x - dg - pad, y).rgb;\n" +
        "    col0 = mix(b, a, l0.g / (l0.r + l0.g));\n" +
        "    cost0 = length(a - b) + (l0.r + l0.g) * 0.003;\n" +
        "  }\n" +
        "  vec3 col1 = base; highp float cost1 = 999.0;\n" +
        "  if (l0.b >= 0.5 && l0.a >= 0.5) {\n" +
        "    highp float db = l0.b * sc; highp float da = l0.a * sc;\n" +
        "    vec3 a = 0.55 * samplePx(x + 0.643 * db, y - 0.766 * db).rgb\n" +
        "           + 0.45 * samplePx(x + 0.643 * (db + pad), y - 0.766 * (db + pad)).rgb;\n" +
        "    vec3 b = 0.55 * samplePx(x - 0.643 * da, y + 0.766 * da).rgb\n" +
        "           + 0.45 * samplePx(x - 0.643 * (da + pad), y + 0.766 * (da + pad)).rgb;\n" +
        "    col1 = mix(b, a, l0.a / (l0.b + l0.a));\n" +
        "    cost1 = length(a - b) + (l0.b + l0.a) * 0.002;\n" +
        "  }\n" +
        "  vec3 col2 = base; highp float cost2 = 999.0;\n" +
        "  if (l1.r >= 0.5 && l1.g >= 0.5) {\n" +
        "    highp float dr = l1.r * sc; highp float dg = l1.g * sc;\n" +
        "    vec3 a = 0.55 * samplePx(x, y + dr).rgb + 0.45 * samplePx(x, y + dr + pad).rgb;\n" +
        "    vec3 b = 0.55 * samplePx(x, y - dg).rgb + 0.45 * samplePx(x, y - dg - pad).rgb;\n" +
        "    col2 = mix(b, a, l1.g / (l1.r + l1.g));\n" +
        "    cost2 = length(a - b) + (l1.r + l1.g) * 0.003;\n" +
        "  }\n" +
        "  vec3 col3 = base; highp float cost3 = 999.0;\n" +
        "  if (l1.b >= 0.5 && l1.a >= 0.5) {\n" +
        "    highp float db = l1.b * sc; highp float da = l1.a * sc;\n" +
        "    vec3 a = 0.55 * samplePx(x + 0.819 * db, y + 0.574 * db).rgb\n" +
        "           + 0.45 * samplePx(x + 0.819 * (db + pad), y + 0.574 * (db + pad)).rgb;\n" +
        "    vec3 b = 0.55 * samplePx(x - 0.819 * da, y - 0.574 * da).rgb\n" +
        "           + 0.45 * samplePx(x - 0.819 * (da + pad), y - 0.574 * (da + pad)).rgb;\n" +
        "    col3 = mix(b, a, l1.a / (l1.b + l1.a));\n" +
        "    cost3 = length(a - b) + (l1.b + l1.a) * 0.003;\n" +
        "  }\n" +
        "  highp float minC = min(min(cost0, cost1), min(cost2, cost3));\n" +
        "  if (minC > 900.0) return base;\n" +
        "  highp float w0 = (cost0 < 900.0) ? exp(-(cost0 - minC) * 22.0) : 0.0;\n" +
        "  highp float w1 = (cost1 < 900.0) ? exp(-(cost1 - minC) * 22.0) : 0.0;\n" +
        "  highp float w2 = (cost2 < 900.0) ? exp(-(cost2 - minC) * 22.0) : 0.0;\n" +
        "  highp float w3 = (cost3 < 900.0) ? exp(-(cost3 - minC) * 22.0) : 0.0;\n" +
        "  vec3 filled = (col0 * w0 + col1 * w1 + col2 * w2 + col3 * w3) / max(w0 + w1 + w2 + w3, 0.0001);\n" +
        "  return mix(base, filled, maskA);\n" +
        "}\n" +
        "\n" +
        "void evalBandSlope(highp float x, highp float ty, highp float yTop, highp float yBot,\n" +
        "                   highp float s, highp float ts, inout vec3 bestCol, inout highp float bestCost,\n" +
        "                   inout vec3 accCol, inout highp float accW) {\n" +
        "  highp float ss = s * ts;\n" +
        "  highp float xt = x - ss * ty;\n" +
        "  highp float xb = x + ss * (1.0 - ty);\n" +
        "  highp float dy = 2.0 * ts;\n" +
        "  vec3 ct = 0.6 * samplePx(xt, yTop).rgb + 0.4 * samplePx(xt, yTop - dy).rgb;\n" +
        "  vec3 cb = 0.6 * samplePx(xb, yBot).rgb + 0.4 * samplePx(xb, yBot + dy).rgb;\n" +
        "  highp float cost = length(ct - cb) + abs(s) * 0.0008;\n" +
        "  vec3 ci = mix(ct, cb, ty);\n" +
        "  if (cost < bestCost) {\n" +
        "    bestCost = cost;\n" +
        "    bestCol = ci;\n" +
        "  }\n" +
        "  highp float w = exp(-cost * 24.0);\n" +
        "  accCol += ci * w;\n" +
        "  accW += w;\n" +
        "}\n" +
        "\n" +
        "vec3 inpaintTextBandAdaptive(vec3 base, highp float x, highp float y,\n" +
        "                             highp float x0, highp float x1, highp float y0, highp float y1,\n" +
        "                             highp float yTop, highp float yBot, highp float ts) {\n" +
        "  highp float ty = clamp((y - yTop) / max(yBot - yTop, 1.0), 0.0, 1.0);\n" +
        "  vec3 bestCol = base;\n" +
        "  highp float bestCost = 999.0;\n" +
        "  vec3 accCol = vec3(0.0);\n" +
        "  highp float accW = 0.0;\n" +
        "  evalBandSlope(x, ty, yTop, yBot, -22.0, ts, bestCol, bestCost, accCol, accW);\n" +
        "  evalBandSlope(x, ty, yTop, yBot, -15.0, ts, bestCol, bestCost, accCol, accW);\n" +
        "  evalBandSlope(x, ty, yTop, yBot,  -9.0, ts, bestCol, bestCost, accCol, accW);\n" +
        "  evalBandSlope(x, ty, yTop, yBot,  -4.0, ts, bestCol, bestCost, accCol, accW);\n" +
        "  evalBandSlope(x, ty, yTop, yBot,   0.0, ts, bestCol, bestCost, accCol, accW);\n" +
        "  evalBandSlope(x, ty, yTop, yBot,   4.0, ts, bestCol, bestCost, accCol, accW);\n" +
        "  evalBandSlope(x, ty, yTop, yBot,   9.0, ts, bestCol, bestCost, accCol, accW);\n" +
        "  evalBandSlope(x, ty, yTop, yBot,  15.0, ts, bestCol, bestCost, accCol, accW);\n" +
        "  evalBandSlope(x, ty, yTop, yBot,  22.0, ts, bestCol, bestCost, accCol, accW);\n" +
        "  vec3 bg = (accW > 0.0001) ? (accCol / accW) : bestCol;\n" +
        "  highp float r2 = 2.0 * ts;\n" +
        "  highp float rd = 1.5 * ts;\n" +
        "  highp float d0 = length(base - bg);\n" +
        "  highp float d1 = length(samplePx(x - r2, y).rgb - bg);\n" +
        "  highp float d2 = length(samplePx(x + r2, y).rgb - bg);\n" +
        "  highp float d3 = length(samplePx(x, y - r2).rgb - bg);\n" +
        "  highp float d4 = length(samplePx(x, y + r2).rgb - bg);\n" +
        "  highp float d5 = length(samplePx(x - rd, y - rd).rgb - bg);\n" +
        "  highp float d6 = length(samplePx(x + rd, y + rd).rgb - bg);\n" +
        "  highp float maxD = max(max(max(d0, d1), max(d2, d3)), max(d4, max(d5, d6)));\n" +
        "  highp float edgeX = clamp(min(x - x0, x1 - x) / (3.0 * ts), 0.0, 1.0);\n" +
        "  highp float edgeY = clamp(min(y - y0, y1 - y) / (2.5 * ts), 0.0, 1.0);\n" +
        "  highp float strokeMask = smoothstep(0.05, 0.13, maxD) * min(edgeX, edgeY);\n" +
        "  return mix(base, bg, strokeMask);\n" +
        "}\n" +
        "\n" +
        "void main() {\n" +
        "  vec4 base = sample(tc);\n" +
        "  vec3 col = base.rgb;\n" +
        "  highp float x = v_px.x;\n" +
        "  highp float y = v_px.y;\n" +
        "  highp float fw = u_frame_size.x;\n" +
        "  highp float fh = u_frame_size.y;\n" +
        "  // Ring scales the top-left logo linearly with fh/720 at a fixed (24,23) px margin,\n" +
        "  // and scales the corner text bands by ~1.333x between 720p and 1080p at ~22 px margins.\n" +
        "  highp float sc = fh / 720.0;\n" +
        "  highp float ts = 1.0 + (sc - 1.0) * 0.6667;\n" +
        "\n" +
        "  highp float trX0 = fw - 22.0 - 314.0 * ts;\n" +
        "  highp float tr1X1 = fw - 22.0 - 58.0 * ts;\n" +
        "  highp float tr1Y1 = 15.0 + 26.0 * ts;\n" +
        "  highp float tr2Y1 = 15.0 + 59.0 * ts;\n" +
        "  highp float brX0 = fw - 22.0 - 248.0 * ts;\n" +
        "  highp float brX1 = fw - 12.0;\n" +
        "  highp float brY1 = fh - 15.0;\n" +
        "  highp float brY0 = brY1 - 26.0 * ts;\n" +
        "\n" +
        "  if (x >= 14.0 && x < 24.0 + 118.0 * sc && y >= 14.0 && y < 23.0 + 79.0 * sc) {\n" +
        "    col = inpaintRingLut(col, x, y, (x - 24.0) / sc + 10.0, (y - 23.0) / sc + 9.0, sc);\n" +
        "  } else if (x >= trX0 && x <= tr1X1 && y >= 15.0 && y <= tr1Y1) {\n" +
        "    col = inpaintTextBandAdaptive(col, x, y, trX0, tr1X1, 15.0, tr1Y1, 13.0, tr1Y1 + 2.0, ts);\n" +
        "  } else if (x >= trX0 && x <= fw - 1.0 && y > tr1Y1 && y <= tr2Y1) {\n" +
        "    col = inpaintTextBandAdaptive(col, x, y, trX0, fw - 1.0, tr1Y1, tr2Y1, tr1Y1 - 1.0, tr2Y1 + 2.0, ts);\n" +
        "  } else if (x >= brX0 && x <= brX1 && y >= brY0 && y <= brY1) {\n" +
        "    col = inpaintTextBandAdaptive(col, x, y, brX0, brX1, brY0, brY1, brY0 - 2.0, brY1 + 2.0, ts);\n" +
        "  }\n" +
        "\n" +
        "  gl_FragColor = vec4(col, base.a);\n" +
        "}\n"
}
