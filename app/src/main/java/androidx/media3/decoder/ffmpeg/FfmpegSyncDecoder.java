package androidx.media3.decoder.ffmpeg;

import androidx.annotation.Nullable;
import androidx.media3.common.Format;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.decoder.SimpleDecoderOutputBuffer;
import java.nio.ByteBuffer;

/**
 * The vendored FFmpeg audio decoder, driven one packet at a time on the
 * caller's thread, for Automix's background analysis.
 *
 * Playback drives {@link FfmpegAudioDecoder} through {@code SimpleDecoder}'s
 * queue and decode thread, which suits a renderer. Analysis wants the
 * opposite: a whole track as fast as one core can decode it, with nothing to
 * hand off between threads. {@code decode} is protected, so this lives in the
 * decoder's own package to call it directly. The decoder's queue thread is
 * started by its constructor and simply never given work.
 *
 * In-process is the point. The platform decoders run in another process, and
 * analysing a track through them cost one round trip per 20 ms Opus frame:
 * about five times realtime on a mid-range phone, where FFmpeg in-process is
 * well over a hundred.
 *
 * Not thread-safe. 16-bit interleaved output, native byte order.
 */
@UnstableApi
public final class FfmpegSyncDecoder {

  private final FfmpegAudioDecoder decoder;
  private final DecoderInputBuffer input;
  private final SimpleDecoderOutputBuffer output;

  /** Whether FFmpeg is loaded and has a decoder for [mimeType]. */
  public static boolean supports(@Nullable String mimeType) {
    return mimeType != null && FfmpegLibrary.isAvailable() && FfmpegLibrary.supportsFormat(mimeType);
  }

  public FfmpegSyncDecoder(Format format) throws FfmpegDecoderException {
    int initialInputSize = format.maxInputSize > 0 ? format.maxInputSize : 64 * 1024;
    decoder = new FfmpegAudioDecoder(format, 1, 1, initialInputSize, /* outputFloat= */ false);
    input = decoder.createInputBuffer();
    // Owned here rather than by the decoder's pool, so releasing it is a no-op.
    output = new SimpleDecoderOutputBuffer(buffer -> {});
  }

  /**
   * Decodes one packet. Returns the PCM it produced, from position 0 to its
   * limit, or null when the packet produced none (decoder priming, or data
   * FFmpeg rejected and skipped, as MediaCodec would). The buffer is reused by
   * the next call.
   */
  @Nullable
  public ByteBuffer decode(byte[] data, int offset, int length, long timeUs)
      throws FfmpegDecoderException {
    input.clear();
    input.ensureSpaceForWrite(length);
    ByteBuffer inputData = input.data;
    if (inputData == null) {
      throw new FfmpegDecoderException("No input buffer");
    }
    inputData.put(data, offset, length);
    input.flip();
    input.timeUs = timeUs;
    output.shouldBeSkipped = false;
    FfmpegDecoderException error = decoder.decode(input, output, /* reset= */ false);
    if (error != null) {
      throw error;
    }
    if (output.shouldBeSkipped || output.data == null || !output.data.hasRemaining()) {
      return null;
    }
    return output.data;
  }

  /** The output's channel count, known once the first packet has produced audio. */
  public int getChannelCount() {
    return decoder.getChannelCount();
  }

  /** The output's sample rate, known once the first packet has produced audio. */
  public int getSampleRate() {
    return decoder.getSampleRate();
  }

  public void release() {
    decoder.release();
  }
}
