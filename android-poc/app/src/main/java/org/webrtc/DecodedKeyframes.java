package org.webrtc;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Remembers which decoded frames were keyframes, so the renderer can tell when one reaches the
 * screen. TrueDecodeTimeVideoDecoderFactory marks the decoder's output buffer; WebRTC hands that
 * same Java buffer object on to the video sink, so the sink can look it up by identity.
 */
public final class DecodedKeyframes {
  private static final Map<VideoFrame.Buffer, Boolean> KEYFRAMES =
      Collections.synchronizedMap(new WeakHashMap<>());

  private DecodedKeyframes() {}

  static void mark(VideoFrame.Buffer buffer) {
    KEYFRAMES.put(buffer, Boolean.TRUE);
  }

  /** True once for a buffer that came out of the decoder as a keyframe. */
  public static boolean consume(VideoFrame.Buffer buffer) {
    return KEYFRAMES.remove(buffer) != null;
  }
}
