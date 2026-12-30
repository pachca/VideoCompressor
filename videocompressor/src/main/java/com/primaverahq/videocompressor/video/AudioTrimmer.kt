package com.primaverahq.videocompressor.video

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG
import android.media.MediaCodec.BUFFER_FLAG_END_OF_STREAM
import android.media.MediaCodecInfo.CodecProfileLevel.AACObjectLC
import android.media.MediaExtractor
import android.media.MediaFormat
import com.primaverahq.videocompressor.utils.ClipTimeline
import com.primaverahq.videocompressor.utils.getIntegerCompat
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.ByteBuffer

/** Only decoded PCM inside the clip may cross into the new AAC stream. */
@SuppressLint("InlinedApi") // Optional MediaFormat keys are strings; older codecs omit unknown keys.
internal class AudioTrimmer(
    private val source: MediaFormat,
    private val clip: ClipTimeline,
    private val muxer: MP4Builder
) {
    private val rate = source.getInteger(MediaFormat.KEY_SAMPLE_RATE)
    private val channels = source.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
    private val frameBytes = channels * 2
    private val selection = PcmClip(clip, rate, frameBytes)
    private var framesQueued = 0L
    private var framesEncoded = 0L
    private var track = -1
    private val encoded = MediaCodec.BufferInfo()

    suspend fun transcode(extractor: MediaExtractor, index: Int) {
        check(channels in 1..2 && rate in 8000..48000) {
            "Cannot trim audio with $channels channels at $rate Hz"
        }
        // Decode preroll for the AAC overlap window. Seeking to zero can skip
        // negative-PTS priming packets at the start of the file.
        val prerollUs = 2 * AAC_FRAMES * 1_000_000L / rate
        if (clip.startUs > prerollUs) {
            extractor.seekTo(clip.startUs - prerollUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        }
        if (extractor.sampleTrackIndex != index || extractor.sampleTime >= clip.endUs) return
        // The extractor's timestamps already include MP4 edits. Don't also
        // skip samples at the point where the decoder happens to start.
        source.setInteger(MediaFormat.KEY_ENCODER_DELAY, 0)
        source.setInteger(MediaFormat.KEY_ENCODER_PADDING, 0)
        val target = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
        }
        val decoder = MediaCodec.createDecoderByType(checkNotNull(source.getString(MediaFormat.KEY_MIME)))
        try {
            decoder.configure(source, null, null, 0)
            decoder.start()
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            try {
                encoder.configure(target, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                encoder.start()
                decode(extractor, index, decoder, encoder)
                if (framesQueued == 0L) return
                encode(encoder, null)
                check(track >= 0) { "AAC encoder produced no audio" }
                muxer.finishAudio(track, framesQueued, encoderDelay(encoder))
            } finally {
                encoder.release()
            }
        } finally {
            decoder.release()
        }
    }

    private fun encoderDelay(encoder: MediaCodec): Long {
        val delay = encoder.outputFormat.getIntegerCompat(MediaFormat.KEY_ENCODER_DELAY, -1)
        if (delay >= 0) return delay.toLong()
        // Android's FDK AAC-LC encoders emit two priming packets but don't
        // expose encoder-delay on all platform versions.
        return when (encoder.name) {
            "c2.android.aac.encoder", "OMX.google.aac.encoder" -> 2L * AAC_FRAMES
            else -> error("Unknown AAC encoder delay for ${encoder.name}")
        }
    }

    private suspend fun decode(
        extractor: MediaExtractor,
        index: Int,
        decoder: MediaCodec,
        encoder: MediaCodec
    ) {
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var packetInClip = false
        var idle = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val input = if (inputDone) -1 else decoder.dequeueInputBuffer(0)
            if (input >= 0) {
                if (extractor.sampleTrackIndex != index || extractor.sampleTime >= clip.endUs) {
                    decoder.queueInputBuffer(input, 0, 0, 0, BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    if (extractor.sampleTime >= clip.startUs) packetInClip = true
                    val size = extractor.readSampleData(checkNotNull(decoder.getInputBuffer(input)), 0)
                    check(size > 0) { "Cannot read audio packet" }
                    decoder.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }
            val output = decoder.dequeueOutputBuffer(info, if (input >= 0) 0 else WAIT_US)
            idle = if (input < 0 && output == MediaCodec.INFO_TRY_AGAIN_LATER) idle + 1 else 0
            check(idle < MAX_IDLE_WAITS) { "Audio decoder stalled" }
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val format = decoder.outputFormat
                check(format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == rate &&
                    format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == channels &&
                    format.getIntegerCompat(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) ==
                        AudioFormat.ENCODING_PCM_16BIT
                ) { "Unsupported decoded audio format: $format" }
            }
            if (output < 0) continue
            if (info.size > 0 && info.flags and BUFFER_FLAG_CODEC_CONFIG == 0) {
                val pcm = checkNotNull(decoder.getOutputBuffer(output))
                pcm.position(info.offset)
                pcm.limit(info.offset + info.size)
                selection.select(pcm, info.presentationTimeUs)
                if (pcm.hasRemaining()) {
                    if (framesQueued == 0L && selection.offsetUs > 0) encodeGap(encoder)
                    encode(encoder, pcm)
                }
            }
            decoder.releaseOutputBuffer(output, false)
            if (info.flags and BUFFER_FLAG_END_OF_STREAM != 0) {
                check(inputDone && (!packetInClip || framesQueued > 0)) { "Incomplete audio decode" }
                return
            }
        }
    }

    // Keep a late start on the sample clock. Some readers count priming twice
    // when an empty edit precedes the edit that skips the AAC encoder delay.
    private suspend fun encodeGap(encoder: MediaCodec) {
        val frames = (selection.offsetUs * rate + 500_000) / 1_000_000
        val silence = ByteBuffer.allocate(AAC_FRAMES * frameBytes)
        while (framesQueued < frames) {
            silence.clear()
            silence.limit(minOf(frames - framesQueued, AAC_FRAMES.toLong()).toInt() * frameBytes)
            encode(encoder, silence)
        }
    }

    /** Drain output while waiting for input space. A null buffer flushes the encoder. */
    private suspend fun encode(encoder: MediaCodec, pcm: ByteBuffer?) {
        var eos = false
        var idle = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val input = if (eos) -1 else encoder.dequeueInputBuffer(0)
            if (input >= 0) {
                val timeUs = framesQueued * 1_000_000 / rate
                if (pcm == null) {
                    encoder.queueInputBuffer(input, 0, 0, timeUs, BUFFER_FLAG_END_OF_STREAM)
                    eos = true
                } else {
                    val buffer = checkNotNull(encoder.getInputBuffer(input))
                    val limit = pcm.limit()
                    val size = minOf(buffer.remaining() / frameBytes * frameBytes, pcm.remaining())
                    check(size > 0) { "AAC input buffer too small" }
                    pcm.limit(pcm.position() + size)
                    buffer.put(pcm)
                    pcm.limit(limit)
                    encoder.queueInputBuffer(input, 0, size, timeUs, 0)
                    framesQueued += size / frameBytes
                }
            }
            val output = encoder.dequeueOutputBuffer(encoded, if (input >= 0) 0 else WAIT_US)
            idle = if (input < 0 && output == MediaCodec.INFO_TRY_AGAIN_LATER) idle + 1 else 0
            check(idle < MAX_IDLE_WAITS) { "AAC encoder stalled" }
            if (output >= 0) {
                if (encoded.size > 0 && encoded.flags and BUFFER_FLAG_CODEC_CONFIG == 0) {
                    if (track < 0) track = muxer.addTrack(encoder.outputFormat, true)
                    encoded.presentationTimeUs = framesEncoded * 1_000_000 / rate
                    muxer.writeSampleData(track, checkNotNull(encoder.getOutputBuffer(output)), encoded, true)
                    framesEncoded += AAC_FRAMES
                }
                encoder.releaseOutputBuffer(output, false)
                if (encoded.flags and BUFFER_FLAG_END_OF_STREAM != 0) {
                    check(eos) { "Premature AAC encoder end of stream" }
                    return
                }
            }
            if (pcm != null && !pcm.hasRemaining()) return
        }
    }

    private companion object {
        const val AAC_FRAMES = 1024
        const val WAIT_US = 10_000L
        const val MAX_IDLE_WAITS = 500
    }
}
