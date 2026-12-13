package org.webrtc;

import android.os.SystemClock;
import android.util.Log;
import androidx.annotation.Nullable;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Hardware decoder factory that reports each frame's real decode time.
 *
 * WebRTC's AndroidVideoDecoder works out decode time with a FIFO: one entry per frame queued, one
 * popped per frame the codec outputs. When the Shield's NVIDIA decoder swallows frames (it does in
 * the burst at the start of a Ring WHEP session), the FIFO falls behind and every later frame
 * reports a decode time that is too long by the missing frames' worth, and the error grows. WebRTC's
 * frame scheduler trusts that number, decides every frame will be late, and drops most of them
 * before decoding: the session plays at ~1 fps with jitterBufferDelay ~0 and decode times of
 * 0.5-2.6 s (measured on the Shield, 10 Dec 2026, in about one session in four).
 *
 * This wraps the hardware decoder and times each frame by its own timestamp instead. It lives in
 * org.webrtc to use DefaultVideoDecoderFactory's package-private constructor, so the software
 * fallback stays wired exactly as in the stock factory.
 *
 * It also marks keyframes on their way out (DecodedKeyframes), for KeyframeSmoothingDrawer, and
 * releases the hardware decoder on its own thread (see TrueDecodeTimeDecoder#release).
 */
public final class TrueDecodeTimeVideoDecoderFactory implements VideoDecoderFactory {
  private static final String TAG = "DecodeTimeFix";

  private final HardwareVideoDecoderFactory hardware;

  private TrueDecodeTimeVideoDecoderFactory(@Nullable EglBase.Context sharedContext) {
    this.hardware = new HardwareVideoDecoderFactory(sharedContext);
  }

  /** Same as {@code new DefaultVideoDecoderFactory(ctx)}, but hardware decoders report true decode times. */
  public static VideoDecoderFactory createDefault(@Nullable EglBase.Context sharedContext) {
    return new DefaultVideoDecoderFactory(new TrueDecodeTimeVideoDecoderFactory(sharedContext));
  }

  /**
   * Waits (up to timeoutMs) for decoders still being released in the background. Call before
   * releasing the EGL context they share, e.g. when the whole WebRTC engine is torn down.
   */
  public static void awaitPendingReleases(long timeoutMs) {
    try {
      RELEASER.submit(() -> {}).get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
    } catch (Exception e) {
      Log.w(TAG, "Decoder releases still pending after " + timeoutMs + " ms: " + e);
    }
  }

  @Override
  public VideoCodecInfo[] getSupportedCodecs() {
    return hardware.getSupportedCodecs();
  }

  @Nullable
  @Override
  public VideoDecoder createDecoder(VideoCodecInfo info) {
    VideoDecoder base = hardware.createDecoder(info);
    return base == null ? null : new TrueDecodeTimeDecoder(base);
  }

  /** Releases decoders off WebRTC's threads; one at a time. */
  private static final ExecutorService RELEASER = Executors.newSingleThreadExecutor(r -> {
    Thread t = new Thread(r, "decoder-release");
    t.setDaemon(true);
    return t;
  });

  private static final class TrueDecodeTimeDecoder implements VideoDecoder {
    private static final int MAX_PENDING = 256;
    private static final long LOG_EVERY_MS = 5_000L;

    private final VideoDecoder inner;
    // Frame timestamp (us) -> elapsedRealtime when it went into the decoder.
    private final ConcurrentSkipListMap<Long, Long> startMsByTsUs = new ConcurrentSkipListMap<>();
    // Timestamps (us) of keyframes queued and not yet out.
    private final ConcurrentSkipListSet<Long> keyTsUs = new ConcurrentSkipListSet<>();

    // Diagnostics, written on the decoder's output thread except `inputs`.
    private volatile int inputs;
    private int outputs;
    private int unmatched;
    private long reportedSumMs;
    private long trueSumMs;
    private int windowOutputs;
    private long lastLogMs;

    // Set by release(); frames the old decoder still outputs afterwards are dropped.
    private volatile boolean released;
    @Nullable private Future<?> pendingRelease;

    TrueDecodeTimeDecoder(VideoDecoder inner) {
      this.inner = inner;
    }

    @Override
    public VideoCodecStatus initDecode(Settings settings, Callback callback) {
      waitForPendingRelease();
      released = false;
      startMsByTsUs.clear();
      keyTsUs.clear();
      return inner.initDecode(settings, (frame, decodeTimeMs, qp) -> {
        if (released) {
          return; // the codec's output thread delivers after release(); WebRTC expects nothing now
        }
        long tsUs = frame.getTimestampNs() / 1000L;
        if (keyTsUs.remove(tsUs)) {
          DecodedKeyframes.mark(frame.getBuffer());
        }
        keyTsUs.headSet(tsUs).clear();
        Integer fixed = trueDecodeTime(tsUs, decodeTimeMs);
        callback.onDecodedFrame(frame, fixed, qp);
      });
    }

    @Override
    public VideoCodecStatus decode(EncodedImage frame, DecodeInfo info) {
      long tsUs = frame.captureTimeNs / 1000L;
      startMsByTsUs.put(tsUs, SystemClock.elapsedRealtime());
      if (startMsByTsUs.size() > MAX_PENDING) {
        startMsByTsUs.pollFirstEntry();
      }
      if (frame.frameType == EncodedImage.FrameType.VideoFrameKey) {
        keyTsUs.add(tsUs);
      }
      inputs++;
      return inner.decode(frame, info);
    }

    @Nullable
    private Integer trueDecodeTime(long tsUs, @Nullable Integer reportedMs) {
      long now = SystemClock.elapsedRealtime();
      Long startMs = startMsByTsUs.remove(tsUs);
      // Frames queued before this one that never came out were dropped inside the codec.
      startMsByTsUs.headMap(tsUs).clear();
      outputs++;
      Integer result;
      if (startMs != null) {
        result = (int) (now - startMs);
      } else {
        unmatched++;
        result = reportedMs;
      }
      if (reportedMs != null && result != null) {
        reportedSumMs += reportedMs;
        trueSumMs += result;
        windowOutputs++;
      }
      if (now - lastLogMs >= LOG_EVERY_MS && windowOutputs > 0) {
        Log.i(TAG, "in=" + inputs + " out=" + outputs + " unmatched=" + unmatched
            + " avgDecode reported=" + (reportedSumMs / windowOutputs) + "ms true="
            + (trueSumMs / windowOutputs) + "ms over " + windowOutputs + " frames");
        reportedSumMs = 0;
        trueSumMs = 0;
        windowOutputs = 0;
        lastLogMs = now;
      }
      return result;
    }

    /**
     * Returns at once and releases the hardware decoder on another thread.
     *
     * AndroidVideoDecoder.release() blocks until its output thread notices, which can take up to
     * its 100 ms dequeue timeout. WebRTC calls it on a thread the *other* live session's video
     * also needs, so closing the old session at each keep-alive swap held up the new session's
     * frames: a 100-140 ms gap on screen right after every swap (measured on the Shield, 10 Dec
     * 2026; the gap ended the same millisecond the old PeerConnection finished closing).
     */
    @Override
    public VideoCodecStatus release() {
      released = true;
      startMsByTsUs.clear();
      keyTsUs.clear();
      final long t0 = SystemClock.elapsedRealtime();
      pendingRelease = RELEASER.submit(() -> {
        VideoCodecStatus status = inner.release();
        Log.d(TAG, "Hardware decoder released off WebRTC's threads in "
            + (SystemClock.elapsedRealtime() - t0) + " ms: " + status);
      });
      return VideoCodecStatus.OK;
    }

    private void waitForPendingRelease() {
      Future<?> pending = pendingRelease;
      pendingRelease = null;
      if (pending == null) {
        return;
      }
      try {
        pending.get();
      } catch (Exception e) {
        Log.w(TAG, "Earlier decoder release failed: " + e);
      }
    }

    @Override
    public String getImplementationName() {
      return inner.getImplementationName();
    }
  }
}
