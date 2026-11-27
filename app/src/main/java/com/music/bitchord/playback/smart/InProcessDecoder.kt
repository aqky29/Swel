package com.music.bitchord.playback.smart

import android.media.MediaCodec
import android.media.MediaDataSource
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.FfmpegSyncDecoder
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import java.io.EOFException
import java.nio.ByteBuffer
import kotlin.math.min

/**
 * Decodes a track for analysis without leaving the app's process: Media3's
 * extractors split the container, and the FFmpeg build the player already
 * ships decodes it.
 *
 * The platform decoders run in `media.swcodec`, another process, and the
 * analyzer paid one round trip there per frame. For Opus, whose frames are
 * 20 ms, that held a whole-track decode to about five times realtime on a
 * Helio G99 — 50 s for a four-minute song, three quarters of the analysis.
 * Neither side was busy; both threads sat near 30% waiting on the other.
 *
 * Only Opus and FLAC come here. They are what analysis reads — YouTube's Opus,
 * and lossless files on the device — and neither has an encoder delay that a
 * decoder might or might not trim, so the timeline this produces is the one
 * the player plays. Opus's pre-skip is the exception that proves it: it is
 * trimmed here exactly as MediaCodec trims it. AAC and MP3 carry priming
 * whose handling differs between decoders, and a beat grid is only as good as
 * the timeline it is stated on, so they keep the platform decoder.
 */
@UnstableApi
internal object InProcessDecoder {

    private const val TAG = "BitChordInProcessDecode"

    private val MIME_TYPES = setOf(MimeTypes.AUDIO_OPUS, MimeTypes.AUDIO_FLAC)

    sealed interface Outcome {
        /** Decoded, possibly short of [endSeconds] if the file ran out. */
        class Decoded(val sampleRate: Double, val startSeconds: Double) : Outcome

        /** [abort] answered true; nothing should be made of what was decoded. */
        data object Aborted : Outcome

        /** Not handled here, and nothing was handed to `onBuffer`: decode it another way. */
        class Unsupported(val reason: String) : Outcome
    }

    /**
     * Decodes [source] from its start to [endSeconds], handing each block of
     * 16-bit interleaved PCM to [onBuffer] exactly as the MediaCodec loop does
     * (buffer, info with offset/size/pts, channels, rate).
     */
    fun decode(
        source: MediaDataSource,
        endSeconds: Double,
        abort: () -> Boolean,
        onBuffer: (ByteBuffer, MediaCodec.BufferInfo, Int, Int) -> Unit,
    ): Outcome {
        val length = runCatching { source.size }.getOrDefault(-1L).let { if (it < 0) C.LENGTH_UNSET.toLong() else it }
        val extractor = pickExtractor(source, length) ?: return Outcome.Unsupported("no extractor recognised the container")
        val sink = Sink((endSeconds * 1_000_000).toLong(), abort, onBuffer)
        try {
            extractor.init(sink)
            var input = inputAt(source, 0L, length)
            val holder = PositionHolder()
            while (true) {
                if (abort()) return Outcome.Aborted
                val result = try {
                    extractor.read(input, holder)
                } catch (end: EOFException) {
                    // A cached copy stops where its bytes do, sometimes mid-block.
                    Extractor.RESULT_END_OF_INPUT
                }
                when (result) {
                    Extractor.RESULT_CONTINUE -> Unit
                    Extractor.RESULT_SEEK -> input = inputAt(source, holder.position, length)
                    else -> break
                }
            }
        } catch (finished: Finished) {
            // Reached endSeconds.
        } catch (aborted: Aborted) {
            return Outcome.Aborted
        } catch (refused: Refused) {
            if (!sink.produced) return Outcome.Unsupported(refused.message ?: "refused")
            Log.w(TAG, "In-process decode stopped partway: ${refused.message}")
        } catch (error: Exception) {
            if (!sink.produced) return Outcome.Unsupported("${error.javaClass.simpleName}: ${error.message}")
            // What was decoded stands; the caller's short-decode check judges it.
            Log.w(TAG, "In-process decode stopped partway", error)
        } finally {
            runCatching { extractor.release() }
            sink.release()
        }
        if (!sink.produced) return Outcome.Unsupported("no audio produced")
        return Outcome.Decoded(sink.sampleRate.toDouble(), sink.startUs / 1_000_000.0)
    }

    /** The first of Media3's extractors that recognises [source], or null. */
    private fun pickExtractor(source: MediaDataSource, length: Long): Extractor? {
        val candidates = DefaultExtractorsFactory().createExtractors()
        var chosen: Extractor? = null
        for (candidate in candidates) {
            if (chosen == null) {
                val sniffed = try {
                    candidate.sniff(inputAt(source, 0L, length))
                } catch (error: Exception) {
                    false
                }
                if (sniffed) {
                    chosen = candidate
                    continue
                }
            }
            runCatching { candidate.release() }
        }
        return chosen
    }

    private fun inputAt(source: MediaDataSource, position: Long, length: Long): ExtractorInput =
        DefaultExtractorInput(SourceReader(source, position), position, length)

    private class SourceReader(private val source: MediaDataSource, private var position: Long) : DataReader {
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            val read = source.readAt(position, buffer, offset, length)
            if (read <= 0) return C.RESULT_END_OF_INPUT
            position += read
            return read
        }
    }

    private class Finished : RuntimeException(null, null, false, false)
    private class Aborted : RuntimeException(null, null, false, false)
    private class Refused(message: String) : RuntimeException(message, null, false, false)

    /** Takes the first audio track and decodes each of its samples as it is completed. */
    private class Sink(
        private val endUs: Long,
        private val abort: () -> Boolean,
        private val onBuffer: (ByteBuffer, MediaCodec.BufferInfo, Int, Int) -> Unit,
    ) : ExtractorOutput {
        private var audio: AudioTrackOutput? = null

        val produced: Boolean get() = audio?.produced == true
        val sampleRate: Int get() = audio?.sampleRate ?: 0
        val startUs: Long get() = audio?.startUs?.takeIf { it != C.TIME_UNSET } ?: 0L

        override fun track(id: Int, type: Int): TrackOutput =
            if (type == C.TRACK_TYPE_AUDIO && audio == null) {
                AudioTrackOutput(endUs, abort, onBuffer).also { audio = it }
            } else {
                DiscardingTrackOutput()
            }

        override fun endTracks() = Unit

        override fun seekMap(seekMap: SeekMap) = Unit

        fun release() {
            audio?.release()
        }
    }

    private class AudioTrackOutput(
        private val endUs: Long,
        private val abort: () -> Boolean,
        private val onBuffer: (ByteBuffer, MediaCodec.BufferInfo, Int, Int) -> Unit,
    ) : TrackOutput {
        private var format: Format? = null
        private var decoder: FfmpegSyncDecoder? = null
        private var bytes = ByteArray(64 * 1024)
        private var pending = 0
        private val info = MediaCodec.BufferInfo()

        /** Output frames still to drop: Opus's pre-skip, as MediaCodec drops it. */
        private var skipFrames = 0
        private var emittedFrames = 0L

        var produced = false
            private set
        var sampleRate = 0
            private set
        var startUs = C.TIME_UNSET
            private set

        override fun format(format: Format) {
            val mime = format.sampleMimeType
            if (mime !in MIME_TYPES) throw Refused("$mime is left to MediaCodec")
            if (!FfmpegSyncDecoder.supports(mime)) throw Refused("FFmpeg has no $mime decoder")
            if (this.format == null && mime == MimeTypes.AUDIO_OPUS) skipFrames = opusPreSkip(format)
            this.format = format
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            ensure(pending + length)
            val read = input.read(bytes, pending, length)
            if (read == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                throw EOFException()
            }
            pending += read
            return read
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            ensure(pending + length)
            data.readBytes(bytes, pending, length)
            pending += length
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            if (cryptoData != null) throw Refused("encrypted")
            val start = pending - offset - size
            if (start >= 0 && size > 0) decodePacket(start, size, timeUs)
            // Whatever follows this sample belongs to the next one.
            if (offset > 0) System.arraycopy(bytes, pending - offset, bytes, 0, offset)
            pending = offset
        }

        private fun decodePacket(start: Int, size: Int, timeUs: Long) {
            if (abort()) throw Aborted()
            val format = format ?: throw Refused("sample before format")
            val decoder = decoder ?: FfmpegSyncDecoder(format).also { decoder = it }
            if (startUs == C.TIME_UNSET) startUs = timeUs
            val pcm = decoder.decode(bytes, start, size, timeUs) ?: return
            val channels = decoder.channelCount
            val rate = decoder.sampleRate
            if (channels <= 0 || rate <= 0) return
            val frameBytes = 2 * channels
            var frames = pcm.remaining() / frameBytes
            var byteOffset = 0
            if (skipFrames > 0) {
                val skip = min(skipFrames, frames)
                skipFrames -= skip
                frames -= skip
                byteOffset = skip * frameBytes
            }
            if (frames <= 0) return
            // Stated from frames emitted rather than from each packet's own
            // time: the audio is continuous, and this is the timeline
            // MediaCodec's output presents once it has trimmed the pre-skip.
            val ptsUs = startUs + emittedFrames * 1_000_000L / rate
            if (ptsUs > endUs) throw Finished()
            info.set(byteOffset, frames * frameBytes, ptsUs, 0)
            onBuffer(pcm, info, channels, rate)
            emittedFrames += frames
            sampleRate = rate
            produced = true
        }

        private fun ensure(capacity: Int) {
            if (capacity > bytes.size) bytes = bytes.copyOf(maxOf(capacity, bytes.size * 2))
        }

        fun release() {
            runCatching { decoder?.release() }
            decoder = null
        }

        /** Pre-skip from the OpusHead header (bytes 10–11, little-endian, in 48 kHz samples). */
        private fun opusPreSkip(format: Format): Int {
            val head = format.initializationData.firstOrNull() ?: return 0
            if (head.size < 12) return 0
            return (head[10].toInt() and 0xFF) or ((head[11].toInt() and 0xFF) shl 8)
        }
    }
}
