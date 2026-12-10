package org.webrtc;

import android.os.SystemClock;
import android.util.Log;
import androidx.annotation.Nullable;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;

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
 * It also marks keyframes on their way out (DecodedKeyframes), for KeyframeSmoothingDrawer.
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

    TrueDecodeTimeDecoder(VideoDecoder inner) {
      this.inner = inner;
    }

    @Override
    public VideoCodecStatus initDecode(Settings settings, Callback callback) {
      startMsByTsUs.clear();
      keyTsUs.clear();
      return inner.initDecode(settings, (frame, decodeTimeMs, qp) -> {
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

    @Override
    public VideoCodecStatus release() {
      startMsByTsUs.clear();
      keyTsUs.clear();
      return inner.release();
    }

    @Override
    public String getImplementationName() {
      return inner.getImplementationName();
    }
  }
}
