package com.builtbymac.ringshield

import android.content.Context
import android.media.AudioAttributes
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.PlatformSoftwareVideoDecoderFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class PrewarmedOffer(
    val peerConnection: PeerConnection,
    val sdpOffer: String,
    val createdAtMonoMs: Long,
    val videoTrackDeferred: CompletableDeferred<VideoTrack>,
    val audioTrackDeferred: CompletableDeferred<AudioTrack>,
    val iceConnectedDeferred: CompletableDeferred<Long>,
)

/**
 * Manages a single shared EglBase + PeerConnectionFactory and fast WHEP PeerConnections.
 *
 * Audio playout starts muted and uses USAGE_ASSISTANCE_ACCESSIBILITY (STREAM_ACCESSIBILITY),
 * which routes to HDMI at full volume and is exempt from STREAM_MUSIC mute so Live TV
 * can be muted in the background while Doorbell audio plays clearly.
 */
class WebRtcEngine(
    private val context: Context,
    private val softwareDecoder: Boolean,
    private val minPlayoutDelayMs: Int = 100,
    private val fixDecodeTime: Boolean = true,
) {
    val eglBase: EglBase = EglBase.create()
    private val audioDeviceModule = JavaAudioDeviceModule.builder(context)
        .setUseHardwareAcousticEchoCanceler(false)
        .setUseHardwareNoiseSuppressor(false)
        .setUseLowLatency(true)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        .createAudioDeviceModule()
        .apply {
            setSpeakerMute(true)
            setMicrophoneMute(true)
        }

    private val factory: PeerConnectionFactory

    /**
     * All PeerConnection create / negotiate / close work runs on this one background thread
     * (the AppRTC pattern), never on the Android main thread. `PeerConnection.close()` and
     * `dispose()` block until the transports and the MediaCodec decoder are torn down, which
     * takes hundreds of ms on the Shield. On the main thread that stalled the TextureView
     * compositor, so the live picture froze at every 24 s keep-alive rollover. One thread also
     * keeps create and close strictly ordered, and the factory is disposed only after every close.
     */
    private val controlExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "webrtc-control") }
    private val controlDispatcher = controlExecutor.asCoroutineDispatcher()

    init {
        val fieldTrials = if (minPlayoutDelayMs > 0) {
            val maxMs = maxOf(minPlayoutDelayMs + 500, 1000)
            "WebRTC-ForcePlayoutDelay/min_ms:$minPlayoutDelayMs,max_ms:$maxMs/"
        } else {
            ""
        }
        Log.i(TAG, "Initializing PeerConnectionFactory (fieldTrials='$fieldTrials')")
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context)
                .setFieldTrials(fieldTrials)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )
        val decoderFactory = if (softwareDecoder) {
            Log.i(TAG, "Using PlatformSoftwareVideoDecoderFactory (OMX.google.h264.decoder CPU mode, zero NVDEC contention)")
            PlatformSoftwareVideoDecoderFactory(eglBase.eglBaseContext)
        } else if (fixDecodeTime) {
            // Stock AndroidVideoDecoder misreports decode time once the Shield's decoder swallows a
            // frame, and WebRTC then drops ~95% of frames (~1 fps sessions); see
            // org.webrtc.TrueDecodeTimeVideoDecoderFactory.
            Log.i(TAG, "Using HW MediaCodec with per-frame decode timing (fixDecodeTime)")
            org.webrtc.TrueDecodeTimeVideoDecoderFactory.createDefault(eglBase.eglBaseContext)
        } else {
            Log.i(TAG, "Using DefaultVideoDecoderFactory (Tegra X1+ HW MediaCodec preferred)")
            DefaultVideoDecoderFactory(eglBase.eglBaseContext)
        }
        factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(audioDeviceModule)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
    }

    /**
     * Creates a PeerConnection, generates an SDP offer, and performs bounded fast ICE
     * gathering.
     *
     * When [fastHostOnly] is true (cold doorbell press / Alexa command with no prewarm ready),
     * resolves immediately on the first IPv4 `host` candidate (~30 ms instead of ~450 ms STUN wait):
     * Ring's WHEP servers sit on public AWS IPs and learn our NAT mapping via `prflx` on the first
     * outbound STUN binding packet. Background pre-warming keeps [fastHostOnly] = false so full
     * `srflx` candidates are gathered off the critical path.
     */
    suspend fun prepareOffer(cfg: PocConfig, fastHostOnly: Boolean = false): PrewarmedOffer =
        withContext(controlDispatcher) { prepareOfferOnControlThread(cfg, fastHostOnly) }

    private suspend fun prepareOfferOnControlThread(cfg: PocConfig, fastHostOnly: Boolean): PrewarmedOffer {
        val videoTrackDeferred = CompletableDeferred<VideoTrack>()
        val audioTrackDeferred = CompletableDeferred<AudioTrack>()
        val iceConnectedDeferred = CompletableDeferred<Long>()
        val srflxOrComplete = CompletableDeferred<Unit>()
        val expectedSrflx = 1
        val srflxCount = java.util.concurrent.atomic.AtomicInteger(0)

        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.kinesisvideo.us-east-1.amazonaws.com:443").createIceServer(),
        )
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }

        val pc = factory.createPeerConnection(
            rtcConfig,
            object : PeerConnection.Observer {
                override fun onIceCandidate(candidate: IceCandidate) {
                    Log.d(TAG, "Gathered ICE candidate: ${candidate.sdp}")
                    if (fastHostOnly && candidate.sdp.contains(" typ host ") && !candidate.sdp.contains(":")) {
                        srflxOrComplete.complete(Unit)
                    } else if (candidate.sdp.contains(" typ srflx ")) {
                        if (srflxCount.incrementAndGet() >= expectedSrflx) {
                            srflxOrComplete.complete(Unit)
                        }
                    }
                }

                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                    Log.d(TAG, "ICE gathering -> $state")
                    if (state == PeerConnection.IceGatheringState.COMPLETE) {
                        srflxOrComplete.complete(Unit)
                    }
                }

                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                    Log.i(TAG, "ICE connection -> $state")
                    if (state == PeerConnection.IceConnectionState.CONNECTED ||
                        state == PeerConnection.IceConnectionState.COMPLETED
                    ) {
                        iceConnectedDeferred.complete(SystemClock.elapsedRealtime())
                    }
                }

                override fun onTrack(transceiver: RtpTransceiver) {
                    val track = transceiver.receiver.track()
                    Log.i(TAG, "onTrack: kind=${track?.kind()} id=${track?.id()} enabled=${track?.enabled()}")
                    when (track) {
                        is VideoTrack -> {
                            track.setEnabled(true)
                            videoTrackDeferred.complete(track)
                        }
                        is AudioTrack -> {
                            // Keep muted by default until user clicks the Liquid Glass Audio orb
                            track.setEnabled(false)
                            audioTrackDeferred.complete(track)
                        }
                    }
                }

                override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
                override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
                override fun onAddStream(stream: MediaStream) = Unit
                override fun onRemoveStream(stream: MediaStream) = Unit
                override fun onDataChannel(channel: DataChannel) = Unit
                override fun onRenegotiationNeeded() = Unit
                override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = Unit
            }
        ) ?: error("PeerConnectionFactory.createPeerConnection returned null")

        pc.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
        )
        if (cfg.includeAudioTransceiver) {
            // Ring WHEP requires recvonly on all media tracks (m=video and m=audio)
            pc.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY)
            )
        }

        val offer = createOfferSuspend(pc)
        setLocalDescriptionSuspend(pc, offer)

        // Wait for ICE gathering to finish (bounded by gatherBudgetMs) so local candidates are
        // embedded in the single WHEP POST offer.
        val gatherBudgetMs = if (fastHostOnly) minOf(cfg.iceGatherBudgetMs, 180L) else cfg.iceGatherBudgetMs
        withTimeoutOrNull(gatherBudgetMs) { srflxOrComplete.await() }

        val gatheredSdp = pc.localDescription?.description ?: offer.description
        val candCount = gatheredSdp.lineSequence().count { it.startsWith("a=candidate:") }
        Log.i(TAG, "Offer ready with $candCount ICE candidate(s) (fastHostOnly=$fastHostOnly)")
        val finalSdp = if (cfg.stripTwcc) stripTwccFromSdp(gatheredSdp) else gatheredSdp
        return PrewarmedOffer(
            peerConnection = pc,
            sdpOffer = finalSdp,
            createdAtMonoMs = SystemClock.elapsedRealtime(),
            videoTrackDeferred = videoTrackDeferred,
            audioTrackDeferred = audioTrackDeferred,
            iceConnectedDeferred = iceConnectedDeferred,
        )
    }

    suspend fun applyAnswer(offer: PrewarmedOffer, sdpAnswer: String, stripTwcc: Boolean) = withContext(controlDispatcher) {
        val noTwcc = if (stripTwcc) stripTwccFromSdp(sdpAnswer) else sdpAnswer
        val cleaned = decoupleAudioSyncFromSdp(noTwcc)
        setRemoteDescriptionSuspend(
            offer.peerConnection,
            SessionDescription(SessionDescription.Type.ANSWER, cleaned)
        )
    }

    fun attachVideoSink(track: VideoTrack, sink: VideoSink) {
        track.addSink(sink)
    }

    fun setDoorbellAudioEnabled(track: AudioTrack?, enabled: Boolean) {
        runCatching {
            track?.setEnabled(enabled)
            track?.setVolume(if (enabled) 5.0 else 0.0)
        }
        runCatching { audioDeviceModule.setSpeakerMute(!enabled) }
        Log.i(TAG, "Doorbell WebRTC audio playout -> ${if (enabled) "ENABLED (vol=5.0x)" else "MUTED"}")
    }

    /** Closes the PeerConnection asynchronously on the control thread; returns immediately. */
    fun closeOffer(offer: PrewarmedOffer?) {
        if (offer == null) return
        runCatching {
            controlExecutor.execute {
                val t0 = SystemClock.elapsedRealtime()
                runCatching { offer.peerConnection.close() }
                runCatching { offer.peerConnection.dispose() }
                Log.d(TAG, "PeerConnection closed off the main thread in ${SystemClock.elapsedRealtime() - t0} ms")
            }
        }.onFailure { Log.w(TAG, "closeOffer after release: ${it.message}") }
    }

    fun release() {
        // Queued behind any pending closes so the factory outlives every PeerConnection.
        runCatching {
            controlExecutor.execute {
                // PeerConnections closed above handed their hardware decoders to a background
                // releaser; they share eglBase, so let them finish first.
                org.webrtc.TrueDecodeTimeVideoDecoderFactory.awaitPendingReleases(2_000L)
                runCatching { factory.dispose() }
                runCatching { audioDeviceModule.release() }
                runCatching { eglBase.release() }
            }
        }
        controlExecutor.shutdown()
        runCatching { controlExecutor.awaitTermination(3, TimeUnit.SECONDS) }
    }

    private suspend fun createOfferSuspend(pc: PeerConnection): SessionDescription {
        val deferred = CompletableDeferred<SessionDescription>()
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription) {
                deferred.complete(desc)
            }
            override fun onCreateFailure(err: String?) {
                deferred.completeExceptionally(IllegalStateException("createOffer failed: $err"))
            }
            override fun onSetSuccess() = Unit
            override fun onSetFailure(err: String?) = Unit
        }, MediaConstraints())
        return deferred.await()
    }

    private suspend fun setLocalDescriptionSuspend(pc: PeerConnection, desc: SessionDescription) {
        val deferred = CompletableDeferred<Unit>()
        pc.setLocalDescription(object : SdpObserver {
            override fun onSetSuccess() { deferred.complete(Unit) }
            override fun onSetFailure(err: String?) {
                deferred.completeExceptionally(IllegalStateException("setLocalDescription failed: $err"))
            }
            override fun onCreateSuccess(d: SessionDescription) = Unit
            override fun onCreateFailure(err: String?) = Unit
        }, desc)
        deferred.await()
    }

    private suspend fun setRemoteDescriptionSuspend(pc: PeerConnection, desc: SessionDescription) {
        val deferred = CompletableDeferred<Unit>()
        pc.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() { deferred.complete(Unit) }
            override fun onSetFailure(err: String?) {
                deferred.completeExceptionally(IllegalStateException("setRemoteDescription failed: $err"))
            }
            override fun onCreateSuccess(d: SessionDescription) = Unit
            override fun onCreateFailure(err: String?) = Unit
        }, desc)
        deferred.await()
    }

    companion object {
        private const val TAG = "WebRtcEngine"

        /**
         * Strips `transport-cc` RTCP feedback & header extension lines so Ring's send-side
         * bandwidth estimator does not probe resolutions up/down on stream startup.
         */
        fun stripTwccFromSdp(sdp: String): String =
            sdp.lineSequence()
                .map { it.trimEnd('\r') }
                .filter { it.isNotEmpty() }
                .filterNot { line -> line.contains("rtcp-fb:") && line.contains("transport-cc") }
                .joinToString("\r\n") + "\r\n"

        /**
         * Decouples WebRTC's RtpStreamsSynchronizer (A/V lip-sync) by giving the `m=audio`
         * section a distinct msid stream ID from `m=video`.
         *
         * On real Ring `button_press` events, Ring bursts ~800 ms of pre-roll audio while video
         * sits at ~120 ms; when both share an msid, WebRTC stalls/drops video frames across the
         * entire session chasing the draining audio jitter buffer — even while doorbell audio is
         * muted. Audio still plays normally when unmuted, without dragging video pacing.
         */
        fun decoupleAudioSyncFromSdp(sdp: String): String {
            var inAudio = false
            val out = ArrayList<String>()
            for (raw in sdp.lineSequence()) {
                val line = raw.trimEnd('\r')
                if (line.isEmpty()) continue
                if (line.startsWith("m=")) {
                    inAudio = line.startsWith("m=audio")
                }
                val rewritten = if (inAudio) {
                    when {
                        line.startsWith("a=msid:") -> {
                            val rest = line.removePrefix("a=msid:").trim()
                            val parts = rest.split(" ", limit = 2)
                            if (parts[0].isNotEmpty() && parts[0] != "-") {
                                if (parts.size == 2) "a=msid:${parts[0]}-audio ${parts[1]}"
                                else "a=msid:${parts[0]}-audio"
                            } else line
                        }
                        line.startsWith("a=ssrc:") && line.contains(" msid:") -> {
                            val idx = line.indexOf(" msid:")
                            val prefix = line.substring(0, idx + 6)
                            val rest = line.substring(idx + 6).trim()
                            val parts = rest.split(" ", limit = 2)
                            if (parts[0].isNotEmpty() && parts[0] != "-") {
                                if (parts.size == 2) "$prefix${parts[0]}-audio ${parts[1]}"
                                else "$prefix${parts[0]}-audio"
                            } else line
                        }
                        else -> line
                    }
                } else {
                    line
                }
                out.add(rewritten)
            }
            return out.joinToString("\r\n") + "\r\n"
        }
    }
}
