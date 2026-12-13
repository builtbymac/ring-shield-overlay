package com.builtbymac.ringshield

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/**
 * Persists a lightweight diagnostic trace of the latest session (`last_session_diag.txt`) and
 * latest real doorbell ring (`last_real_ring_diag.txt`) in the app's external files directory so
 * real-world events (e.g. a ring during 4K HDR playback) can be inspected hours later after logcat
 * has wrapped.
 */
object SessionDiagLog {
    private const val MAX_LINES = 250
    private val writer = Executors.newSingleThreadExecutor { r ->
        Thread(r, "session-diag-log").apply { isDaemon = true }
    }
    private val tsFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    @Volatile private var filesDir: File? = null
    private var lineCount = 0
    private var isRealRing = false

    fun startSession(context: Context, realRing: Boolean, header: String) {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        filesDir = dir
        val ts = synchronized(tsFormat) { tsFormat.format(Date()) }
        writer.execute {
            runCatching {
                dir.mkdirs()
                lineCount = 0
                isRealRing = realRing
                val line = "$ts | START $header\n"
                File(dir, "last_session_diag.txt").writeText(line, Charsets.UTF_8)
                if (realRing) {
                    File(dir, "last_real_ring_diag.txt").writeText(line, Charsets.UTF_8)
                }
            }
        }
    }

    fun log(tag: String, msg: String) {
        val dir = filesDir ?: return
        val ts = synchronized(tsFormat) { tsFormat.format(Date()) }
        writer.execute {
            if (lineCount >= MAX_LINES) return@execute
            lineCount++
            runCatching {
                val line = "$ts | $tag: $msg\n"
                File(dir, "last_session_diag.txt").appendText(line, Charsets.UTF_8)
                if (isRealRing) {
                    File(dir, "last_real_ring_diag.txt").appendText(line, Charsets.UTF_8)
                }
            }
        }
    }
}
