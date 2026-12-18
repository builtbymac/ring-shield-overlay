package com.builtbymac.ringshield

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicReference

class DoorbellOverlayService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var cfg: PocConfig
    private lateinit var latencyLogger: LatencyLogger
    private lateinit var overlayManager: OverlayManager
    private lateinit var webrtc: WebRtcEngine
    private lateinit var relay: RelayClient
    private lateinit var backgroundMediaCtrl: BackgroundMediaController

    private var reconnectJob: Job? = null
    private var prewarmExpiryJob: Job? = null
    private var activeSessionJob: Job? = null
    private var rolloverJob: Job? = null
    private var statsJob: Job? = null
    private var upstreamWarmJob: Job? = null
    @Volatile private var lastUpstreamWarmMonoMs: Long = 0L

    private var prewarmedOffer: PrewarmedOffer? = null
    private var activeOffer: PrewarmedOffer? = null
    private var activeVideoTrack: org.webrtc.VideoTrack? = null
    private var activeAudioTrack: org.webrtc.AudioTrack? = null
    private var isDoorbellAudioEnabled: Boolean = false
    private var activeRenderer: TextureViewRenderer? = null
    private var activeSessionUrl: String? = null
    /** elapsedRealtime() when the live WHEP session was requested from Ring; 0 when none. */
    private var activeSessionStartedMonoMs: Long = 0L
    /** elapsedRealtime() when the live session's video went on screen; 0 when none. */
    private var activeSessionShownMonoMs: Long = 0L
    private var activeDeviceId: String? = null

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    /** One offscreen frame through the real video path now, so the first doorbell frame isn't slow; see RenderPathWarmup. */
    private fun warmUpVideoPath() {
        if (cfg.softwareDecoder) return
        val ctx = applicationContext
        val egl = webrtc.eglBase.eglBaseContext
        val watermark = cfg.cropRingWatermark
        val smooth = cfg.smoothKeyframes
        Thread({ RenderPathWarmup.run(ctx, egl, watermark, smooth) }, "video-path-warmup").start()
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        enterForeground()

        cfg = ConfigStore.load(this)
        latencyLogger = LatencyLogger(this)
        overlayManager = OverlayManager(this)
        webrtc = WebRtcEngine(applicationContext, cfg.softwareDecoder, cfg.minPlayoutDelayMs, cfg.fixDecodeTime)
        warmUpVideoPath()
        relay = RelayClient(
            cfg = cfg,
            onEvent = { ev -> scope.launch { handleRelayEvent(ev) } },
            onCommand = { cmd -> scope.launch { handleRemoteCommand(cmd) } },
            onConnectionChanged = { connected ->
                isRelayConnected = connected
                if (connected) {
                    reconnectJob?.cancel()
                    reconnectJob = null
                    relay.sendOverlayState(overlayManager.isShowing, overlayManager.isFullscreen)
                } else if (!relay.isStopped) {
                    scheduleReconnect()
                }
            }
        )
        backgroundMediaCtrl = BackgroundMediaController(this) { pkg, muted ->
            scope.launch { relay.setAppAudioMute(pkg, muted) }
        }

        registerNetworkWatcher()
        relay.connect()
        scope.launch { SnapshotStore.preloadFrostedPreview(applicationContext) }
        scope.launch { prewarmPipeline() }
        startUpstreamWarmLoop()
        Log.i(TAG, "Service started (mode=${cfg.mode}, relay=${cfg.relayUrl}, swDec=${cfg.softwareDecoder})")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always answer startForegroundService() idempotently to avoid RemoteServiceException
        enterForeground()

        when (intent?.action) {
            ACTION_TEST_TRIGGER, ACTION_SHOW_DOORBELL -> {
                scope.launch { handleRemoteCommand("show") }
            }
            ACTION_SHOW_FULLSCREEN -> {
                scope.launch { handleRemoteCommand("fullscreen") }
            }
            ACTION_TOGGLE_FULLSCREEN -> {
                scope.launch { handleRemoteCommand("toggle_fullscreen") }
            }
            ACTION_DISMISS -> {
                scope.launch { handleRemoteCommand("dismiss") }
            }
            ACTION_RELOAD_CONFIG -> {
                reloadConfig()
            }
            else -> {
                if (activeOffer == null && prewarmedOffer == null) {
                    scope.launch { prewarmPipeline() }
                }
            }
        }
        return START_STICKY
    }

    private fun reloadConfig() {
        val prev = cfg
        cfg = ConfigStore.load(this)
        Log.i(TAG, "Reloaded config.json (corner=${cfg.corner}, size=${cfg.overlayWidthPx}x${cfg.overlayHeightPx}, dur=${cfg.overlayDurationSec}s, crop=${cfg.cropRingWatermark}, dot=${cfg.showLiveDot}, bar=${cfg.showCountdownBar}, delay=${cfg.minPlayoutDelayMs}ms, paceBuf=${cfg.playoutBufferMs}ms)")
        val engineChanged = prev.softwareDecoder != cfg.softwareDecoder ||
            prev.minPlayoutDelayMs != cfg.minPlayoutDelayMs ||
            prev.fixDecodeTime != cfg.fixDecodeTime
        if (engineChanged) {
            stopActiveStream()
            clearPrewarm()
            webrtc.release()
            webrtc = WebRtcEngine(applicationContext, cfg.softwareDecoder, cfg.minPlayoutDelayMs, cfg.fixDecodeTime)
        }
        val drawerChanged = cfg.cropRingWatermark != prev.cropRingWatermark || cfg.smoothKeyframes != prev.smoothKeyframes
        if (engineChanged || drawerChanged) {
            warmUpVideoPath()
        }
    }

    private fun handleRemoteCommand(action: String) {
        Log.i(TAG, "Handling overlay command: $action (showing=${overlayManager.isShowing}, fullscreen=${overlayManager.isFullscreen})")
        val activeOverlay = overlayManager.isShowing && !overlayManager.isHiding
        when (action.lowercase()) {
            "toggle_fullscreen" -> {
                if (activeOverlay) {
                    overlayManager.toggleFullscreen()
                } else {
                    triggerOnDemand(startFullscreen = false)
                }
            }
            "show" -> {
                if (!activeOverlay) {
                    triggerOnDemand(startFullscreen = false)
                } else if (overlayManager.isFullscreen) {
                    overlayManager.setFullscreen(false)
                }
            }
            "fullscreen" -> {
                if (activeOverlay) {
                    overlayManager.setFullscreen(true)
                } else {
                    triggerOnDemand(startFullscreen = true)
                }
            }
            "dismiss" -> {
                if (activeOverlay) {
                    overlayManager.dismissAnimated()
                } else {
                    stopActiveStream()
                }
            }
        }
    }

    private fun triggerOnDemand(startFullscreen: Boolean) {
        startDoorbellOverlay(
            event = RelayRingEvent(
                eventId = "ondemand_${System.currentTimeMillis()}",
                eventType = "button_press",
                deviceId = cfg.deviceId.takeIf { it.isNotBlank() },
                ringEventTsMs = System.currentTimeMillis(),
                relayRxTsMs = System.currentTimeMillis(),
                synthetic = true,
            ),
            startFullscreen = startFullscreen,
            keepAliveUntilDismissed = startFullscreen,
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        upstreamWarmJob?.cancel()
        upstreamWarmJob = null
        unregisterNetworkWatcher()
        stopActiveStream()
        clearPrewarm()
        relay.close()
        webrtc.release()
        scope.cancel()
        isRelayConnected = false
        super.onDestroy()
    }

    private fun isDisplayInteractive(): Boolean = runCatching {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.isInteractive
    }.getOrDefault(true)

    /**
     * Keeps the Pi relay's upstream TCP+TLS socket to `api.amazonvision.com` hot while the TV
     * is awake (zero Ring camera wake / zero battery drain), cutting ~500 ms off cold WHEP RTT.
     */
    private fun startUpstreamWarmLoop() {
        if (upstreamWarmJob?.isActive == true) return
        upstreamWarmJob = scope.launch {
            delay(3_000L)
            while (true) {
                val now = SystemClock.elapsedRealtime()
                if (isRelayConnected &&
                    isDisplayInteractive() &&
                    !overlayManager.isShowing &&
                    now - lastUpstreamWarmMonoMs >= UPSTREAM_WARM_INTERVAL_MS
                ) {
                    if (relay.warmUpstreamTls()) {
                        lastUpstreamWarmMonoMs = SystemClock.elapsedRealtime()
                    }
                }
                delay(UPSTREAM_WARM_POLL_MS)
            }
        }
    }

    private fun triggerUpstreamWarmIfStale(minAgeMs: Long = 20_000L) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastUpstreamWarmMonoMs < minAgeMs) return
        lastUpstreamWarmMonoMs = now
        scope.launch {
            if (!relay.warmUpstreamTls()) {
                lastUpstreamWarmMonoMs = 0L
            }
        }
    }

    private suspend fun handleRelayEvent(event: RelayRingEvent) {
        val type = event.eventType.lowercase()
        Log.i(TAG, "Received event type=$type device=${event.deviceId} synthetic=${event.synthetic}")

        if (!isDisplayInteractive()) {
            Log.i(TAG, "Ignoring relay event type=$type while Shield display is asleep/standby")
            return
        }

        when {
            type.contains("motion") || type.contains("person") -> {
                triggerUpstreamWarmIfStale()
                event.thumbnailUrl?.let { thumbUrl ->
                    scope.launch {
                        val bytes = relay.downloadThumbnailBytes(thumbUrl) ?: return@launch
                        SnapshotStore.saveBytes(applicationContext, bytes)
                    }
                }
                val hasFreshPrewarm = prewarmedOffer?.let {
                    SystemClock.elapsedRealtime() - it.createdAtMonoMs <= cfg.prewarmTtlMs / 2
                } == true
                if (cfg.mode == TriggerMode.MOTION_PREWARM && activeOffer == null && !hasFreshPrewarm) {
                    prewarmPipeline()
                }
            }
            type.contains("button") || type.contains("ding") || type.contains("press") -> {
                if (overlayManager.isShowing && activeOffer != null) {
                    Log.i(TAG, "Doorbell overlay already active on repeat $type — keeping live stream & extending timer")
                    overlayManager.extendAutoDismiss()
                } else {
                    startDoorbellOverlay(event)
                }
            }
            else -> Log.d(TAG, "Ignoring non-doorbell event type=$type")
        }
    }

    /**
     * Zero-side-effect pre-warming: creates the PeerConnection and finishes local STUN ICE
     * gathering BEFORE the visitor presses the button — no Ring API call, no blue LED,
     * no battery drain, and zero risk of suppressing the physical doorbell chime.
     */
    private suspend fun prewarmPipeline() {
        clearPrewarm()
        runCatching {
            val t0 = SystemClock.elapsedRealtime()
            val offer = webrtc.prepareOffer(cfg)
            if (activeOffer != null || overlayManager.isShowing) {
                webrtc.closeOffer(offer)
                return
            }
            prewarmedOffer = offer
            Log.i(TAG, "Pipeline pre-warmed in ${SystemClock.elapsedRealtime() - t0} ms (TTL=${cfg.prewarmTtlMs} ms)")
            prewarmExpiryJob = scope.launch {
                delay(cfg.prewarmTtlMs)
                if (prewarmedOffer === offer) {
                    Log.d(TAG, "Pre-warmed PeerConnection expired unused; closing")
                    clearPrewarm()
                }
            }
        }.onFailure { Log.w(TAG, "Pre-warm failed: ${it.message}") }
    }

    private fun clearPrewarm() {
        prewarmExpiryJob?.cancel()
        prewarmExpiryJob = null
        webrtc.closeOffer(prewarmedOffer)
        prewarmedOffer = null
    }

    private fun startDoorbellOverlay(
        event: RelayRingEvent,
        startFullscreen: Boolean = false,
        keepAliveUntilDismissed: Boolean = false,
    ) {
        activeSessionJob?.cancel()
        stopActiveStream()

        val deviceId = event.deviceId ?: cfg.deviceId
        if (deviceId.isBlank()) {
            Log.e(TAG, "No deviceId in event or config.json; cannot start WHEP stream")
            return
        }
        activeDeviceId = deviceId

        val freshPrewarm = prewarmedOffer?.takeIf {
            SystemClock.elapsedRealtime() - it.createdAtMonoMs <= cfg.prewarmTtlMs
        }
        prewarmExpiryJob?.cancel()
        prewarmExpiryJob = null
        if (freshPrewarm != null) {
            prewarmedOffer = null
        } else {
            clearPrewarm()
        }

        val trial = TrialTimestamps(
            eventId = event.eventId,
            eventType = event.eventType,
            mode = cfg.mode,
            softwareDecoder = cfg.softwareDecoder,
            usedPrewarm = freshPrewarm != null,
            synthetic = event.synthetic,
            ringEventTsMs = event.ringEventTsMs,
            relayRxTsMs = event.relayRxTsMs,
        )

        SessionDiagLog.startSession(
            applicationContext,
            realRing = !event.synthetic,
            header = "event=${event.eventType} synthetic=${event.synthetic} fs=$startFullscreen prewarm=${freshPrewarm != null} " +
                "crop=${cfg.cropRingWatermark} smooth=${cfg.smoothKeyframes} swDec=${cfg.softwareDecoder} " +
                "minDelay=${cfg.minPlayoutDelayMs} paceBuf=${cfg.playoutBufferMs}"
        )

        activeSessionJob = scope.launch {
            val localOfferRef = AtomicReference<PrewarmedOffer?>(null)
            val localSessionUrlRef = AtomicReference<String?>(null)
            try {
                // Start offer prep + Ring WHEP POST immediately in parallel with WindowManager
                // overlay inflation so UI setup (~80-200 ms) is completely off the critical path.
                // (prepareOffer / startWhep / applyAnswer each hop internally to their IO/control
                // dispatchers, while state fields stay safely confined to Main.)
                val whepDeferred = async(start = CoroutineStart.UNDISPATCHED) {
                    val offer = freshPrewarm ?: webrtc.prepareOffer(cfg, fastHostOnly = true)
                    localOfferRef.set(offer)
                    activeOffer = offer
                    trial.iceReadyMonoMs = SystemClock.elapsedRealtime()

                    val whepSentAt = SystemClock.elapsedRealtime()
                    trial.whepSentMonoMs = whepSentAt
                    val answer = relay.startWhep(deviceId, offer.sdpOffer)
                    lastUpstreamWarmMonoMs = SystemClock.elapsedRealtime()
                    localSessionUrlRef.set(answer.sessionUrl)
                    trial.whepAnswerMonoMs = SystemClock.elapsedRealtime()
                    trial.ringServerRttMs = answer.ringRttMs
                    activeSessionUrl = answer.sessionUrl
                    activeSessionStartedMonoMs = whepSentAt

                    webrtc.applyAnswer(offer, answer.sdpAnswer, cfg.stripTwcc)
                    offer
                }

                val renderer = overlayManager.showOverlay(
                    cfg = cfg,
                    eglContext = webrtc.eglBase.eglBaseContext,
                    startFullscreen = startFullscreen,
                    keepAliveUntilDismissed = keepAliveUntilDismissed,
                    onFirstFrameVisible = {
                        val now = SystemClock.elapsedRealtime()
                        if (activeSessionShownMonoMs == 0L) activeSessionShownMonoMs = now
                        if (trial.firstFrameMonoMs == null) {
                            trial.firstFrameMonoMs = now
                            trial.overlayVisibleMonoMs = now
                            trial.success = true
                            latencyLogger.record(trial)
                        }
                        // Capture a clean exposed live frame at t=2.2s for the next frosted Liquid Glass connecting screen
                        scope.launch {
                            delay(2_200L)
                            val bmp = overlayManager.captureSnapshotBitmap() ?: return@launch
                            try {
                                SnapshotStore.saveBitmap(applicationContext, bmp)
                            } finally {
                                bmp.recycle()
                            }
                        }
                    },
                    onKeepAliveActivated = {
                        armSeamlessRollover(deviceId)
                    },
                    onToggleAudio = {
                        toggleDoorbellAudio()
                    },
                    onOverlayStateChanged = { showing, fullscreen ->
                        relay.sendOverlayState(showing, fullscreen)
                    },
                    onAutoDismiss = {
                        if (!trial.success && trial.error == null) {
                            trial.error = "overlay_timeout_no_video_frame"
                            latencyLogger.record(trial)
                        }
                        stopActiveStream()
                    }
                ) ?: error("Overlay permission missing (grant SYSTEM_ALERT_WINDOW)")

                // If Ring webhook carried a fresh activity thumbnail URL, upgrade the frosted preview while connecting
                event.thumbnailUrl?.let { thumbUrl ->
                    scope.launch {
                        val bytes = relay.downloadThumbnailBytes(thumbUrl) ?: return@launch
                        val frosted = SnapshotStore.saveBytes(applicationContext, bytes) ?: return@launch
                        overlayManager.updateFrostedPreview(frosted)
                    }
                }

                val offer = whepDeferred.await()

                // Bind remote AudioTrack as soon as it arrives (stays muted unless user toggled audio ON)
                if (cfg.includeAudioTransceiver) {
                    scope.launch {
                        runCatching {
                            val audioTrack = withTimeout(10_000L) { offer.audioTrackDeferred.await() }
                            withContext(Dispatchers.Main.immediate) {
                                if (activeOffer === offer) {
                                    activeAudioTrack = audioTrack
                                    webrtc.setDoorbellAudioEnabled(audioTrack, isDoorbellAudioEnabled)
                                }
                            }
                        }
                    }
                }

                // Wait for remote VideoTrack & attach directly to GPU TextureViewRenderer
                val videoTrack = withTimeout(10_000L) { offer.videoTrackDeferred.await() }
                withContext(Dispatchers.Main.immediate) {
                    activeVideoTrack = videoTrack
                    activeRenderer = renderer
                    webrtc.attachVideoSink(videoTrack, renderer)
                }

                // Track ICE connection time for telemetry
                trial.iceConnectedMonoMs = withTimeout(10_000L) { offer.iceConnectedDeferred.await() }

                // Always arm background rollover & choppy/stall recovery while the overlay is open:
                // Ring cuts off every WHEP session at ~21-22 s, whereas a 20 s un-hovered PiP timer
                // starts at first video frame (~t=4s -> t=24s) and would otherwise freeze for the
                // final 2-3 s or miss recovery if Ring delivers a choppy 1 fps initial session.
                armSeamlessRollover(deviceId)
                startStatsSampler()

                // Log detailed inbound-rtp jitter/freeze/loss stats every 4 s for diagnostics
                repeat(5) { sampleIdx ->
                    delay(4_000L)
                    if (activeOffer !== offer) return@repeat
                    offer.peerConnection.getStats { report ->
                        report.statsMap.values
                            .filter { it.type == "inbound-rtp" }
                            .forEach { s ->
                                val kind = s.members["kind"]
                                val jbDelay = (s.members["jitterBufferDelay"] as? Number)?.toDouble()
                                val jbEmitted = (s.members["jitterBufferEmittedCount"] as? Number)?.toDouble()
                                val avgJbMs = if (jbDelay != null && jbEmitted != null && jbEmitted > 0) {
                                    "%.1f".format((jbDelay / jbEmitted) * 1000.0)
                                } else "n/a"
                                val jitterMs = (s.members["jitter"] as? Number)?.toDouble()?.let { "%.1f".format(it * 1000.0) } ?: "n/a"
                                if (kind == "video") {
                                    Log.i(
                                        TAG,
                                        "RTC stats[#${sampleIdx + 1}]: " +
                                            "${s.members["frameWidth"]}x${s.members["frameHeight"]}@${s.members["framesPerSecond"]}fps " +
                                            "dec=${s.members["framesDecoded"]} drop=${s.members["framesDropped"]} " +
                                            "freezes=${s.members["freezeCount"]}(${s.members["totalFreezesDuration"]}s) " +
                                            "pkts=${s.members["packetsReceived"]} lost=${s.members["packetsLost"]} " +
                                            "nack=${s.members["nackCount"]} pli=${s.members["pliCount"]} " +
                                            "jitter=${jitterMs}ms jb=${avgJbMs}ms impl=${s.members["decoderImplementation"]}"
                                    )
                                } else if (kind == "audio") {
                                    Log.i(
                                        TAG,
                                        "RTC AUDIO stats[#${sampleIdx + 1}]: " +
                                            "pkts=${s.members["packetsReceived"]} bytes=${s.members["bytesReceived"]} " +
                                            "lost=${s.members["packetsLost"]} samples=${s.members["totalSamplesReceived"]} " +
                                            "level=${s.members["audioLevel"]} energy=${s.members["totalAudioEnergy"]} " +
                                            "jitter=${jitterMs}ms jb=${avgJbMs}ms"
                                    )
                                }
                            }
                    }
                }
            } catch (ex: Throwable) {
                val localOffer = localOfferRef.get()
                val localSessionUrl = localSessionUrlRef.get()
                if (ex is kotlinx.coroutines.CancellationException &&
                    ex !is kotlinx.coroutines.TimeoutCancellationException
                ) {
                    // Clean up any offer or WHEP session created by this cancelled attempt without
                    // touching a newer session that may have already replaced it.
                    if (localOffer != null && activeOffer !== localOffer) {
                        webrtc.closeOffer(localOffer)
                    }
                    if (localSessionUrl != null && activeSessionUrl != localSessionUrl) {
                        scope.launch { relay.stopWhep(localSessionUrl) }
                    }
                    throw ex
                }
                Log.e(TAG, "Doorbell overlay session failed: ${ex.message}", ex)
                trial.error = ex.message ?: ex.javaClass.simpleName
                latencyLogger.record(trial)
                if (activeOffer === localOffer) {
                    stopActiveStream()
                }
            }
        }
    }

    /**
     * Ring stops sending video ~21-22 s into each WHEP session (ICE then drops at ~27 s), measured on
     * the Shield on 10 Dec 2026. When the user has chosen to keep watching (on-demand or expanded to fullscreen),
     * silently open a replacement WHEP session in the background and hot-swap the VideoSink once
     * it plays steadily, so playback continues seamlessly until Back.
     *
     * Steadily, not on its first frame: every new session starts with a burst that WebRTC thins out
     * (it dropped 14-50 frames in the first 2 s of each), and swapping straight in put 170-330 ms
     * gaps on screen just after each swap (screen recording on the Shield, 10 Dec 2026), while the
     * old session was still playing smoothly. See [NewSessionSettleProbe] for when it swaps.
     *
     * The replacement is requested `cfg.rolloverAfterMs` (default 15 s) after the *current session*
     * was requested, not after keep-alive was armed, so the new session's first frame (~2-3 s later)
     * arrives before Ring cuts the old one off. It also fires straight away if the live picture stalls,
     * or if Ring delivered a choppy session (~1 fps, seen in about 1 in 7 sessions): the next session
     * is normally smooth. At most [MAX_EARLY_ROLLOVERS_IN_A_ROW] early swaps happen back to back. A failed attempt is retried within
     * seconds instead of waiting another full cycle with a dead session on screen.
     */
    private fun armSeamlessRollover(deviceId: String) {
        if (rolloverJob?.isActive == true) return
        rolloverJob = scope.launch {
            var consecutiveFailures = 0
            var earlyRolloversInARow = 0
            while (overlayManager.isShowing) {
                // Wait until the live session is due for replacement, or its video has stalled or is choppy.
                var stalledForMs = 0L
                var lowFpsFrames = -1
                while (true) {
                    delay(ROLLOVER_POLL_MS)
                    if (!overlayManager.isShowing) return@launch
                    val startedAt = activeSessionStartedMonoMs
                    val current = activeRenderer
                    if (startedAt == 0L || current == null) continue
                    val now = SystemClock.elapsedRealtime()
                    val age = now - startedAt
                    if (age >= cfg.rolloverAfterMs) break
                    val lastFrame = current.lastFrameMonoMs
                    if (age >= STALL_MIN_SESSION_AGE_MS && lastFrame != 0L && now - lastFrame >= STALL_ROLLOVER_MS) {
                        stalledForMs = now - lastFrame
                        break
                    }
                    val shownAt = activeSessionShownMonoMs
                    if (earlyRolloversInARow < MAX_EARLY_ROLLOVERS_IN_A_ROW &&
                        shownAt != 0L && now - shownAt >= LOW_FPS_MIN_ON_SCREEN_MS &&
                        age < cfg.rolloverAfterMs - LOW_FPS_WINDOW_MS
                    ) {
                        val frames = current.frameCountSince(now - LOW_FPS_WINDOW_MS)
                        if (frames < LOW_FPS_MIN_FRAMES) {
                            lowFpsFrames = frames
                            break
                        }
                    }
                }
                val renderer = activeRenderer ?: break
                val early = stalledForMs > 0L || lowFpsFrames >= 0

                if (stalledForMs > 0L) {
                    Log.w(TAG, "Live video stalled for $stalledForMs ms: rolling over to a new WHEP session now")
                } else if (lowFpsFrames >= 0) {
                    Log.w(TAG, "LOW_FPS session: $lowFpsFrames frames in ${LOW_FPS_WINDOW_MS} ms: rolling over to a new WHEP session now")
                } else {
                    Log.i(TAG, "Keep-alive active: preparing seamless background WHEP rollover...")
                }
                val rolloverT0 = SystemClock.elapsedRealtime()
                var nextOffer: PrewarmedOffer? = null
                var nextSessionUrl: String? = null
                try {
                    nextOffer = webrtc.prepareOffer(cfg)
                    val whepSentAt = SystemClock.elapsedRealtime()
                    val answer = relay.startWhep(deviceId, nextOffer.sdpOffer)
                    nextSessionUrl = answer.sessionUrl
                    webrtc.applyAnswer(nextOffer, answer.sdpAnswer, cfg.stripTwcc)

                    val nextTrack = withTimeout(8_000L) { nextOffer.videoTrackDeferred.await() }
                    val nextAudioTrack = if (cfg.includeAudioTransceiver) {
                        kotlinx.coroutines.withTimeoutOrNull(1_500L) { nextOffer.audioTrackDeferred.await() }
                    } else null
                    val probeSink = NewSessionSettleProbe()
                    withContext(Dispatchers.Main.immediate) {
                        nextTrack.addSink(probeSink)
                    }
                    withTimeout(8_000L) { probeSink.firstFrame.await() }
                    val swapReason = if (early) "early rollover" else waitForSteadyNewSession(probeSink, renderer)

                    // Atomic hot-swap onto the existing TextureViewRenderer with zero black screen!
                    val oldTrack = activeVideoTrack
                    val oldAudio = activeAudioTrack
                    val oldOffer = activeOffer
                    val oldSessionUrl = activeSessionUrl

                    val swapped = withContext(Dispatchers.Main.immediate) {
                        if (!overlayManager.isShowing || activeRenderer !== renderer) {
                            // Overlay went away meanwhile; stopActiveStream() already closed the old session.
                            nextTrack.removeSink(probeSink)
                            webrtc.closeOffer(nextOffer)
                            nextSessionUrl?.let { scope.launch { relay.stopWhep(it) } }
                            return@withContext false
                        }
                        oldTrack?.let { runCatching { it.removeSink(renderer) } }
                        oldAudio?.let { runCatching { it.setEnabled(false) } }
                        nextTrack.removeSink(probeSink)
                        nextTrack.addSink(renderer)
                        renderer.onStreamSwitched()
                        activeVideoTrack = nextTrack
                        activeAudioTrack = nextAudioTrack
                        webrtc.setDoorbellAudioEnabled(nextAudioTrack, isDoorbellAudioEnabled)
                        activeOffer = nextOffer
                        activeSessionUrl = nextSessionUrl
                        activeSessionStartedMonoMs = whepSentAt
                        activeSessionShownMonoMs = SystemClock.elapsedRealtime()
                        true
                    }
                    if (!swapped) break

                    // Old PeerConnection is torn down on the WebRTC control thread, not here.
                    webrtc.closeOffer(oldOffer)
                    if (oldSessionUrl != null) {
                        scope.launch { relay.stopWhep(oldSessionUrl) }
                    }
                    consecutiveFailures = 0
                    earlyRolloversInARow = if (early) earlyRolloversInARow + 1 else 0
                    Log.i(TAG, "Seamless WHEP rollover complete in ${SystemClock.elapsedRealtime() - rolloverT0} ms — continuous live viewing active (swapped: $swapReason)")
                } catch (ex: Throwable) {
                    webrtc.closeOffer(nextOffer)
                    nextSessionUrl?.let { scope.launch { relay.stopWhep(it) } }
                    // Job cancelled (overlay dismissed): clean up above, then stop. Timeouts are failures.
                    if (ex is kotlinx.coroutines.CancellationException &&
                        ex !is kotlinx.coroutines.TimeoutCancellationException
                    ) throw ex
                    consecutiveFailures++
                    Log.w(TAG, "Background WHEP rollover failed (attempt $consecutiveFailures): ${ex.message}")
                    // The current session is already due, so retry soon rather than after a full cycle.
                    delay((1_000L shl (consecutiveFailures - 1).coerceAtMost(3)).coerceAtMost(8_000L))
                }
            }
        }
    }

    /**
     * Waits until the new session plays steadily before it replaces the old one, but never so long
     * that the old one freezes on screen. Returns why it stopped waiting, for the log.
     */
    private suspend fun waitForSteadyNewSession(probe: NewSessionSettleProbe, oldRenderer: TextureViewRenderer): String {
        val waitStart = SystemClock.elapsedRealtime()
        while (true) {
            val now = SystemClock.elapsedRealtime()
            val settledAfter = probe.settledAfterMs(now)
            if (settledAfter >= 0) return "new session steady after $settledAfter ms"
            val oldLast = oldRenderer.lastFrameMonoMs
            if (oldLast != 0L && now - oldLast >= SWAP_OLD_STALLED_MS) return "old session stalled"
            val oldAge = now - activeSessionStartedMonoMs
            if (oldAge >= SWAP_DEADLINE_SESSION_AGE_MS) return "old session $oldAge ms old"
            if (now - waitStart >= SWAP_MAX_SETTLE_WAIT_MS) return "waited ${now - waitStart} ms"
            if (!overlayManager.isShowing) return "overlay closed"
            delay(SWAP_POLL_MS)
        }
    }

    /**
     * Every 2 s, logs what the *current* session's video receiver did since the last sample:
     * frames received from Ring vs decoded vs dropped, keyframes, packets, loss and recovery requests.
     * Tells a session that Ring sends slowly apart from one the Shield receives but fails to decode.
     */
    private fun startStatsSampler() {
        if (statsJob?.isActive == true) return
        statsJob = scope.launch {
            var sampledOffer: PrewarmedOffer? = null
            var sessionNo = 0
            var prev: Map<String, Double> = emptyMap()
            val keys = listOf(
                "framesReceived", "framesDecoded", "framesDropped", "keyFramesDecoded", "packetsReceived",
                "packetsLost", "nackCount", "pliCount", "firCount", "freezeCount", "jitterBufferDelay",
                "jitterBufferEmittedCount", "totalDecodeTime", "bytesReceived",
            )
            while (overlayManager.isShowing) {
                delay(2_000L)
                val offer = activeOffer ?: continue
                if (offer !== sampledOffer) {
                    sampledOffer = offer
                    sessionNo++
                    prev = emptyMap()
                }
                val thisSession = sessionNo
                val startedAt = activeSessionStartedMonoMs
                val result = kotlinx.coroutines.CompletableDeferred<Pair<Map<String, Double>, String>?>()
                runCatching {
                    offer.peerConnection.getStats { report ->
                        val video = report.statsMap.values.firstOrNull {
                            it.type == "inbound-rtp" && it.members["kind"] == "video"
                        }
                        if (video == null) {
                            result.complete(null)
                        } else {
                            val nums = keys.associateWith { k -> (video.members[k] as? Number)?.toDouble() ?: 0.0 }
                            val codec = (video.members["codecId"] as? String)?.let { report.statsMap[it] }
                            val desc = "${video.members["frameWidth"]}x${video.members["frameHeight"]} " +
                                "fps=${video.members["framesPerSecond"]} impl=${video.members["decoderImplementation"]} " +
                                "codec=${codec?.members?.get("mimeType")} fmtp=${codec?.members?.get("sdpFmtpLine")}"
                            result.complete(nums to desc)
                        }
                    }
                }.onFailure { result.complete(null) }
                val (nums, desc) = kotlinx.coroutines.withTimeoutOrNull(1_500L) { result.await() } ?: continue
                if (activeOffer !== offer) continue
                fun d(k: String) = (nums[k] ?: 0.0) - (prev[k] ?: 0.0)
                val jbMs = if (d("jitterBufferEmittedCount") > 0) d("jitterBufferDelay") / d("jitterBufferEmittedCount") * 1000 else 0.0
                val decMs = if (d("framesDecoded") > 0) d("totalDecodeTime") / d("framesDecoded") * 1000 else 0.0
                val age = if (startedAt != 0L) (SystemClock.elapsedRealtime() - startedAt) / 1000.0 else -1.0
                val sampleLine = "RTC_SAMPLE sess=%d age=%.1fs 2s: recv=%.0f dec=%.0f drop=%.0f key=%.0f pkts=%.0f kB=%.0f lost=%.0f nack=%.0f pli=%.0f fir=%.0f freezes=%.0f jb=%.0fms decT=%.1fms | %s".format(
                    thisSession, age, d("framesReceived"), d("framesDecoded"), d("framesDropped"),
                    d("keyFramesDecoded"), d("packetsReceived"), d("bytesReceived") / 1000, d("packetsLost"),
                    d("nackCount"), d("pliCount"), d("firCount"), d("freezeCount"), jbMs, decMs,
                    if (prev.isEmpty()) desc else "",
                )
                Log.i(TAG, sampleLine)
                SessionDiagLog.log(TAG, sampleLine)
                prev = nums
            }
        }
    }

    private fun toggleDoorbellAudio(): Boolean {
        val nextState = !isDoorbellAudioEnabled
        isDoorbellAudioEnabled = nextState
        if (nextState) {
            backgroundMediaCtrl.onDoorbellAudioEnabled()
            webrtc.setDoorbellAudioEnabled(activeAudioTrack, true)
        } else {
            webrtc.setDoorbellAudioEnabled(activeAudioTrack, false)
            backgroundMediaCtrl.onDoorbellAudioDisabled()
        }
        return nextState
    }

    private fun stopActiveStream() {
        val prevSessionJob = activeSessionJob
        activeSessionJob = null
        prevSessionJob?.cancel()
        rolloverJob?.cancel()
        rolloverJob = null
        statsJob?.cancel()
        statsJob = null
        activeDeviceId = null
        activeSessionStartedMonoMs = 0L
        activeSessionShownMonoMs = 0L

        isDoorbellAudioEnabled = false
        val aTrack = activeAudioTrack
        activeAudioTrack = null
        webrtc.setDoorbellAudioEnabled(aTrack, false)
        backgroundMediaCtrl.onDoorbellAudioDisabled()

        val track = activeVideoTrack
        val rend = activeRenderer
        activeVideoTrack = null
        activeRenderer = null
        // Grab one final live snapshot right before closing so the next connecting preview is maximally fresh
        overlayManager.captureSnapshotBitmap()?.let { finalBmp ->
            scope.launch {
                try {
                    SnapshotStore.saveBitmap(applicationContext, finalBmp)
                } finally {
                    finalBmp.recycle()
                }
            }
        }
        if (track != null && rend != null) {
            runCatching { track.removeSink(rend) }
        }

        overlayManager.hideImmediate()

        val offer = activeOffer
        activeOffer = null
        webrtc.closeOffer(offer)

        val sessionUrl = activeSessionUrl
        activeSessionUrl = null
        if (sessionUrl != null) {
            scope.launch { relay.stopWhep(sessionUrl) }
        }
        if (offer != null && prewarmedOffer == null) {
            scope.launch {
                delay(400L)
                if (activeOffer == null && prewarmedOffer == null) {
                    prewarmPipeline()
                }
            }
        }
    }

    private fun scheduleReconnect() {
        if (reconnectJob?.isActive == true) return
        reconnectJob = scope.launch {
            var waitMs = 1_500L
            while (!isRelayConnected && !relay.isStopped) {
                delay(waitMs)
                Log.i(TAG, "Reconnecting to relay...")
                relay.connect()
                waitMs = (waitMs * 2).coerceAtMost(15_000L)
            }
        }
    }

    private fun registerNetworkWatcher() {
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!isRelayConnected && !relay.isStopped) {
                        scope.launch { relay.connect() }
                    }
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        }
    }

    private fun unregisterNetworkWatcher() {
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            networkCallback?.let { cm.unregisterNetworkCallback(it) }
        }
        networkCallback = null
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.service_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(ch)
    }

    private fun enterForeground() {
        val intent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.service_notification_text))
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(intent)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
    }

    companion object {
        private const val TAG = "DoorbellOverlayService"
        private const val CHANNEL_ID = "ring_shield_listener"
        private const val NOTIFICATION_ID = 1001

        /** Roll over at once if no video frame has arrived for this long. */
        private const val STALL_ROLLOVER_MS = 1_500L
        /** Ignore stalls in a session's first seconds (a doorbell waking up streams sparse frames). */
        private const val STALL_MIN_SESSION_AGE_MS = 10_000L
        private const val ROLLOVER_POLL_MS = 250L
        /** A session showing fewer than this many frames in the window is choppy (Ring sends 25 fps). */
        private const val LOW_FPS_MIN_FRAMES = 15
        private const val LOW_FPS_WINDOW_MS = 3_000L
        /** Judge a session's frame rate only after it has been on screen this long (skips doorbell warm-up). */
        private const val LOW_FPS_MIN_ON_SCREEN_MS = 4_000L
        /** Cap on back-to-back early (stall / choppy) swaps before falling back to the normal schedule. */
        private const val MAX_EARLY_ROLLOVERS_IN_A_ROW = 2
        /** Swap to the new session anyway once the old one shows no frame for this long... */
        private const val SWAP_OLD_STALLED_MS = 600L
        /** ...or once the old session is this old (Ring stops sending at ~21 s)... */
        private const val SWAP_DEADLINE_SESSION_AGE_MS = 19_000L
        /** ...or after waiting this long. */
        private const val SWAP_MAX_SETTLE_WAIT_MS = 4_000L
        private const val SWAP_POLL_MS = 40L
        private const val UPSTREAM_WARM_INTERVAL_MS = 50_000L
        private const val UPSTREAM_WARM_POLL_MS = 10_000L
        const val ACTION_TEST_TRIGGER = "com.builtbymac.ringshield.ACTION_TEST_TRIGGER"
        const val ACTION_SHOW_DOORBELL = "com.builtbymac.ringshield.ACTION_SHOW_DOORBELL"
        const val ACTION_SHOW_FULLSCREEN = "com.builtbymac.ringshield.ACTION_SHOW_FULLSCREEN"
        const val ACTION_TOGGLE_FULLSCREEN = "com.builtbymac.ringshield.ACTION_TOGGLE_FULLSCREEN"
        const val ACTION_DISMISS = "com.builtbymac.ringshield.ACTION_DISMISS"
        const val ACTION_RELOAD_CONFIG = "com.builtbymac.ringshield.ACTION_RELOAD_CONFIG"

        @Volatile var isRelayConnected: Boolean = false
    }
}
