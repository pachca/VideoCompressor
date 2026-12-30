/*
 * This file is part of VideoCompressor library.
 *
 * Originally based on code from the LightCompressor project,
 * licensed under the Apache License, Version 2.0.
 * See: https://github.com/AbedElazizShe/LightCompressor
 *
 * Copyright (C) Abed Elaziz Shehadeh
 * Modifications and additions Copyright (C) 2025 Primavera
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.primaverahq.videocompressor

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.Log
import com.primaverahq.videocompressor.data.Metadata
import com.primaverahq.videocompressor.settings.CompressionSettings
import com.primaverahq.videocompressor.settings.EncoderSelectionMode
import com.primaverahq.videocompressor.utils.ClipTimeline
import com.primaverahq.videocompressor.utils.CompressorUtils
import com.primaverahq.videocompressor.utils.CompressorUtils.findTrack
import com.primaverahq.videocompressor.utils.CompressorUtils.setUpMP4Movie
import com.primaverahq.videocompressor.utils.FastStartOptimizer
import com.primaverahq.videocompressor.utils.FrameLimiter
import com.primaverahq.videocompressor.utils.getIntegerCompat
import com.primaverahq.videocompressor.video.AudioTrimmer
import com.primaverahq.videocompressor.video.InputSurface
import com.primaverahq.videocompressor.video.MP4Builder
import com.primaverahq.videocompressor.video.OutputSurface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer

class VideoCompressor private constructor(private val input: File) {

    private suspend fun compress(
        context: Context,
        settings: CompressionSettings,
        output: File,
        durationMs: Long?
    ) = withContext(Dispatchers.IO) {
        require(input.canonicalFile != output.canonicalFile) {
            "Input and output files must be different"
        }
        if (settings.fastStartOnly) {
            FastStartOptimizer.optimize(input, output)
            return@withContext
        }

        val encoders = selectEncoders(settings.encoderSelectionMode)

        val errors = encoders.associate { name ->
            ensureActive()
            try {
                val cache = File.createTempFile("compress-", ".mp4", context.cacheDir)
                try {
                    attemptCompression(settings, name, cache, durationMs)
                    ensureActive()
                    processOutputFile(settings, cache, output)
                } finally {
                    cache.delete()
                }

                return@withContext
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@associate name to e
            }
        }

        // TODO: improve error propagation to calling code
        throw errors.toList().last().second
    }

    private fun selectEncoders(mode: EncoderSelectionMode): List<String> {
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter {
                it.isEncoder && it.supportedTypes.contains("video/avc")
            }
            .map { it.name }

        return when (mode) {
            // Take the first on the list
            EncoderSelectionMode.DEFAULT -> codecs.take(1)
            EncoderSelectionMode.TRY_ALL -> codecs
        }
    }

    private suspend fun attemptCompression(
        settings: CompressionSettings,
        codecName: String,
        cache: File,
        durationMs: Long?
    ) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(input.absolutePath, null)
            val videoIndex = findTrack(extractor, isVideo = true)
            val clip = settings.trimRange?.let { range ->
                val inputFormat = extractor.getTrackFormat(videoIndex)
                val durationUs = if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) {
                    inputFormat.getLong(MediaFormat.KEY_DURATION)
                } else 0L
                range.resolve(durationUs.takeIf { it > 0 } ?: (durationMs ?: 0L) * 1000)
            }

            MP4Builder(clip?.durationUs).createMovie(setUpMP4Movie(0, cache)).use { mediaMuxer ->
                processVideo(codecName, settings, extractor, mediaMuxer, videoIndex, clip)
                processAudio(extractor, mediaMuxer, clip)
                mediaMuxer.finishMovie()
            }
        } finally {
            extractor.release()
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun processVideo(
        codecName: String?,
        settings: CompressionSettings,
        extractor: MediaExtractor,
        mediaMuxer: MP4Builder,
        videoIndex: Int,
        clip: ClipTimeline?
    ) = withContext(Dispatchers.Default) {
        extractor.selectTrack(videoIndex)
        val startUs = clip?.startUs ?: 0L
        extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

        val inputFormat = extractor.getTrackFormat(videoIndex)

        val frameLimiter = if (settings.maxFrameRate != null || clip != null) {
            val timestamps = readTimestamps(extractor, clip, settings.maxFrameRate != null)
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            settings.maxFrameRate?.let { FrameLimiter(timestamps, it) }
        } else null

        val bufferInfo = MediaCodec.BufferInfo()

        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var inputSurface: InputSurface? = null
        var outputSurface: OutputSurface? = null

        try {
            encoder = createVideoEncoder(inputFormat, settings, codecName)
            inputSurface = InputSurface(encoder.createInputSurface()).apply { makeCurrent() }
            outputSurface = OutputSurface()
            decoder = createVideoDecoder(inputFormat, outputSurface)

            encoder.start()
            decoder.start()

            var inputDone = false
            var reachedEnd = false
            var decoderDone = false
            var outputDone = false

            var videoTrackIndex = -5

            // encoding loop
            while (!outputDone) {
                if (!inputDone) {

                    val index = extractor.sampleTrackIndex

                    if (index == videoIndex && !reachedEnd) {
                        val inputBufferIndex =
                            decoder.dequeueInputBuffer(MEDIACODEC_TIMEOUT_DEFAULT)
                        if (inputBufferIndex >= 0) {
                            val inputBuffer = decoder.getInputBuffer(inputBufferIndex)
                            val chunkSize = extractor.readSampleData(inputBuffer!!, 0)
                            when {
                                chunkSize < 0 -> {

                                    decoder.queueInputBuffer(
                                        inputBufferIndex,
                                        0,
                                        0,
                                        0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                    )
                                    inputDone = true
                                }

                                else -> {

                                    decoder.queueInputBuffer(
                                        inputBufferIndex,
                                        0,
                                        chunkSize,
                                        extractor.sampleTime,
                                        0
                                    )
                                    extractor.advance()

                                }
                            }
                        }

                    } else if (index == -1 || reachedEnd) {
                        val inputBufferIndex =
                            decoder.dequeueInputBuffer(MEDIACODEC_TIMEOUT_DEFAULT)
                        if (inputBufferIndex >= 0) {
                            decoder.queueInputBuffer(
                                inputBufferIndex,
                                0,
                                0,
                                0L,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        }
                    }
                }

                var decoderOutputAvailable = !decoderDone
                var encoderOutputAvailable = true

                loop@ while (decoderOutputAvailable || encoderOutputAvailable) {

                    if (!isActive) {
                        throw CancellationException()
                    }

                    //Encoder
                    val encoderStatus =
                        encoder.dequeueOutputBuffer(bufferInfo, MEDIACODEC_TIMEOUT_DEFAULT)

                    when {
                        encoderStatus == MediaCodec.INFO_TRY_AGAIN_LATER ->
                            encoderOutputAvailable = false

                        encoderStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val newFormat = encoder.outputFormat
                            if (videoTrackIndex == -5)
                                videoTrackIndex = mediaMuxer.addTrack(newFormat, false)
                        }

                        encoderStatus == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                            // ignore this status
                        }

                        encoderStatus < 0 ->
                            throw RuntimeException("unexpected result from encoder.dequeueOutputBuffer: $encoderStatus")

                        else -> {
                            val encodedData = encoder.getOutputBuffer(encoderStatus)
                                ?: throw RuntimeException("encoderOutputBuffer $encoderStatus was null")

                            if (bufferInfo.size > 1) {
                                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                    mediaMuxer.writeSampleData(
                                        videoTrackIndex,
                                        encodedData, bufferInfo, false
                                    )
                                }

                            }

                            outputDone =
                                bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            encoder.releaseOutputBuffer(encoderStatus, false)
                        }
                    }
                    if (encoderStatus != MediaCodec.INFO_TRY_AGAIN_LATER) continue@loop
                    if (decoderDone) break@loop

                    //Decoder
                    val decoderStatus =
                        decoder.dequeueOutputBuffer(bufferInfo, MEDIACODEC_TIMEOUT_DEFAULT)
                    when {
                        decoderStatus == MediaCodec.INFO_TRY_AGAIN_LATER ->
                            decoderOutputAvailable = false

                        decoderStatus == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                            // ignore this status
                        }

                        decoderStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            // ignore this status
                        }

                        decoderStatus < 0 ->
                            throw RuntimeException("unexpected result from decoder.dequeueOutputBuffer: $decoderStatus")

                        else -> {
                            // A reference frame past the cut can precede in-range B-frames
                            // on input. Only decoded presentation times tell us when to stop.
                            val sourceUs = bufferInfo.presentationTimeUs
                            if (clip != null && bufferInfo.size != 0 && sourceUs >= clip.endUs) {
                                reachedEnd = true
                            }
                            val outputUs = if (clip == null) sourceUs else clip.videoTimeUs(sourceUs)
                            val renderUs = outputUs?.takeIf {
                                bufferInfo.size != 0 && frameLimiter?.shouldKeep(it) != false
                            }

                            decoder.releaseOutputBuffer(decoderStatus, renderUs != null)
                            if (renderUs != null) {
                                var errorWait = false
                                try {
                                    outputSurface.awaitNewImage()
                                } catch (e: Exception) {
                                    if (clip != null) throw e
                                    errorWait = true
                                    Log.e(
                                        "Compressor",
                                        e.message ?: "Compression failed at swapping buffer"
                                    )
                                }

                                if (!errorWait) {
                                    outputSurface.drawImage()

                                    inputSurface.setPresentationTime(renderUs * 1000)

                                    inputSurface.swapBuffers()
                                }
                            }
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                decoderDone = true
                                decoderOutputAvailable = false
                                encoder.signalEndOfInputStream()
                            }
                        }
                    }
                }
            }

        } finally {
            decoder?.stop()
            decoder?.release()
            encoder?.stop()
            encoder?.release()
            inputSurface?.release()
            outputSurface?.release()
        }
        extractor.unselectTrack(videoIndex)
    }

    private suspend fun readTimestamps(
        extractor: MediaExtractor,
        clip: ClipTimeline?,
        collectForLimiter: Boolean
    ): LongArray {
        val context = currentCoroutineContext()
        val timestamps = ArrayList<Long>()
        val scanUntilUs = if (collectForLimiter) clip?.endUs else clip?.startUs
        while (true) {
            context.ensureActive()
            // MP4 edit lists can put valid preroll frames before timestamp zero.
            if (extractor.sampleTrackIndex == -1) break
            val timestamp = extractor.sampleTime
            clip?.observeFrame(timestamp)
            // Scan to a sync point to include reordered samples near the cut.
            if (scanUntilUs != null && timestamp >= scanUntilUs &&
                extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
            ) break
            if (collectForLimiter && (clip == null || timestamp in clip.startUs until clip.endUs)) {
                timestamps.add(timestamp - (clip?.startUs ?: 0L))
            }
            if (!extractor.advance()) break
        }
        if (collectForLimiter && clip?.hasPrecedingFrame == true) timestamps.add(0L)
        return timestamps.toLongArray()
    }

    private fun processOutputFile(
        settings: CompressionSettings,
        cache: File,
        output: File
    ) {
        if (settings.fastStart)
            FastStartOptimizer.optimize(cache, output)
        else
            cache.copyTo(output)
    }

    private fun createVideoEncoder(
        inputFormat: MediaFormat,
        settings: CompressionSettings,
        codecName: String?
    ): MediaCodec {
        val encoder = codecName?.let { MediaCodec.createByCodecName(it) }
            ?: throw IllegalStateException()

        val outputFormat = CompressorUtils.createOutputFormat(encoder, inputFormat, settings)

        try {
            encoder.configure(outputFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            encoder.release()
            throw e
        }
        return encoder
    }

    private fun createVideoDecoder(
        format: MediaFormat,
        surface: OutputSurface
    ): MediaCodec {
        val mimeType = format.getString(MediaFormat.KEY_MIME)
            ?: throw IllegalStateException()
        val decoder = MediaCodec.createDecoderByType(mimeType)

        try {
            decoder.configure(format, surface.getSurface(), null, 0)
        } catch (e: Exception) {
            decoder.release()
            throw e
        }
        return decoder
    }

    private suspend fun processAudio(
        extractor: MediaExtractor,
        mediaMuxer: MP4Builder,
        clip: ClipTimeline?
    ) {
        val context = currentCoroutineContext()
        val audioIndex = findTrack(extractor, isVideo = false)
        if (audioIndex >= 0) {
            extractor.selectTrack(audioIndex)
            val audioFormat = extractor.getTrackFormat(audioIndex)
            if (clip != null) {
                try {
                    AudioTrimmer(audioFormat, clip, mediaMuxer).transcode(extractor, audioIndex)
                } finally {
                    extractor.unselectTrack(audioIndex)
                }
                return
            }
            var muxerTrackIndex = -1
            extractor.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var maxBufferSize = audioFormat.getIntegerCompat(MediaFormat.KEY_MAX_INPUT_SIZE, 0)
            val bufferInfo = MediaCodec.BufferInfo()

            if (maxBufferSize <= 0) {
                maxBufferSize = 64 * 1024
            }

            var buffer = ByteBuffer.allocateDirect(maxBufferSize)
            if (Build.VERSION.SDK_INT >= 28) {
                val size = extractor.sampleSize
                if (size > maxBufferSize) {
                    maxBufferSize = (size + 1024).toInt()
                    buffer = ByteBuffer.allocateDirect(maxBufferSize)
                }
            }

            while (extractor.sampleTrackIndex == audioIndex) {
                context.ensureActive()
                val timeUs = extractor.sampleTime
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                if (muxerTrackIndex < 0) {
                    muxerTrackIndex = mediaMuxer.addTrack(audioFormat, true)
                }
                bufferInfo.set(0, size, timeUs, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                mediaMuxer.writeSampleData(muxerTrackIndex, buffer, bufferInfo, true)
                if (!extractor.advance()) break
            }
            extractor.unselectTrack(audioIndex)
        }
    }

    private fun decodeMetadata(): Metadata {
        val retriever = MediaMetadataRetriever()
        return try {
            readMetadata(retriever)
        } finally {
            retriever.release()
        }
    }

    private fun readMetadata(retriever: MediaMetadataRetriever): Metadata {
        runCatching { retriever.setDataSource(input.absolutePath) }.getOrNull()

        val width = retriever
            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            ?.toIntOrNull()
            ?: -1
        val height = retriever
            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            ?.toIntOrNull()
            ?: -1
        val rotation = retriever
            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
            ?.toIntOrNull()
            ?: -1
        val bitrate = retriever
            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
            ?.toIntOrNull()
            ?: -1

        return Metadata(
            width = width,
            height = height,
            rotation = rotation,
            bitrate = bitrate,
            isFastStartOptimized = FastStartOptimizer.isFastStartOptimized(input),
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()?.takeIf { it > 0 }
        )
    }

    companion object {

        private const val MEDIACODEC_TIMEOUT_DEFAULT = 1000L

        /**
         * Compresses a video file or optimizes it for fast-start playback.
         *
         * This function processes the specified input video file and writes the result to the specified
         * output file. Processing is configured using the provided metadata callback. When
         * [CompressionSettings.fastStartOnly] is true, compression is skipped and only fast-start
         * processing is applied.
         *
         * @param context android.content.Context.
         * @param input The input video [File] to process. Must exist and be a valid video file.
         * @param output The output [File] where the processed video will be saved. The caller is responsible
         *        for ensuring that this file can be written to (e.g., proper permissions, writable path).
         *        Compression and fast-start-only processing require input and output to be different files.
         * @param onMetadataDecoded A callback invoked after the input video's metadata is read but before processing begins.
         *        The callback receives an instance of [VideoCompressor] and the parsed [Metadata] from the input video.
         *        Use this to adjust compression parameters or select fast-start-only processing.
         *        [Metadata.isFastStartOptimized] can be used to skip unnecessary fast-start processing.
         *        Return `null` to cancel processing, or an instance of `CompressionSettings` to proceed.
         *
         * @return A [CompressionResult] object indicating the result of the operation (success, failure, or cancellation).
         */
        suspend fun compress(
            context: Context,
            input: File,
            output: File,
            onMetadataDecoded: (VideoCompressor, Metadata) -> CompressionSettings?
        ): CompressionResult {
            val decoder = VideoCompressor(input)
            val metadata = withContext(Dispatchers.IO) {
                decoder.decodeMetadata()
            }
            val settings = onMetadataDecoded.invoke(decoder, metadata)
                ?: return CompressionResult.Cancelled

            return runAsResult {
                decoder.compress(context, settings, output, metadata.durationMs)
            }
        }
    }
}
