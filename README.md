[![JitPack](https://jitpack.io/v/pachca/VideoCompressor.svg)](https://jitpack.io/#pachca/VideoCompressor)

# VideoCompressor

A lightweight Android library for compressing video files using `MediaCodec` or optimizing
MP4 files for fast-start playback without compression.

Based on the [LightCompressor](https://github.com/AbedElazizShe/LightCompressor)
and uses some of its parts.
The API is inspired by Android
[ImageDecoder](https://developer.android.com/reference/android/graphics/ImageDecoder).

## Features

- Compress video files using H.264 codecs
  via [MediaCodec](https://developer.android.com/reference/android/media/MediaCodec)
- Trim video and limit the frame rate during compression
- Optimize MP4 files for fast-start playback without compression
- Inspect video metadata and apply settings before processing
- Coroutines and cancellation
- Compatible with Android 5.0+ (API 21+)

## Usage

Add the JitPack repository to your project level `build.gradle.kts`:

```kotlin
allprojects {
    repositories {
        google()
        maven(url = "https://jitpack.io")
    }
}
```

Add this to your app `build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.github.pachca:VideoCompressor:v2.0.6")
}
```

```kotlin
scope.launch {
    val result = VideoCompressor.compress(
        context = context,

        // Input File
        input = input,

        // Output file (make sure the app can actually write at this path)
        output = output,

        // Callback is fired before the actual compression.
        // Allows setting parameters like video resolution and bitrate.
        onMetadataDecoded = { compressor, metadata ->
            
            // Return a CompressionSettings instance to proceed or null to cancel
            CompressionSettings.Builder()
                .setTargetSize(
                    width = metadata.actualWidth / 2,
                    height = metadata.actualHeight / 2
                )
                .setBitrate(2_000_000)
                .setFastStart(true)
                .allowSizeAdjustments(true)
                .setEncoderSelectionMode(EncoderSelectionMode.TRY_ALL)
                .build()
        }
    )
}
```

### Trimming during compression

Use `setTrimRange()` to compress a section of the input video. For example, return
these settings from `onMetadataDecoded` to keep the clip from 5 to 15 seconds:

```kotlin
CompressionSettings.Builder()
    .setTargetSize(1280, 720)
    .setTrimRange(startMs = 5_000, endMs = 15_000)
    .setMaxFrameRate(30)
    .build()
```

Both times are in milliseconds. The start is inclusive and the end is exclusive.
Omit `startMs` to start at zero, or omit `endMs` to keep the rest of the video.
If `endMs` exceeds the video duration, the clip ends with the video.
`metadata.durationMs` reports the input duration when available, or `null` otherwise.

When trimming, the compressor decodes audio and sends only PCM frames whose start
times fall in the selected interval to a new AAC-LC encoder. It encodes video once.
Without a trim range, audio packets are still copied. Trimming works with
`setFastStart(true)` and cannot be combined with `setFastStartOnly(true)`.

Audio timing is accurate to one PCM frame (about 23 µs at 44.1 kHz) and MP4 movie
timing to one 90 kHz tick. Raw AAC decoders that ignore MP4 timing may also return
encoder priming and up to 1023 padding frames. These are generated during encoding.
Trimming supports mono and stereo at standard AAC rates from 8 to 48 kHz with
compatible Android codecs. Unsupported formats, discontinuous timestamps, or an
unknown encoder delay produce `CompressionResult.Error`.

To run the audio boundary regression, connect one Android device or emulator and run
`python3 videocompressor/src/androidTest/audio_trim.py` from the repository root.
It uses `adb`, FFmpeg (with libx264), and `ffprobe` to check the encoded packets,
decode the full AAC stream without MP4 edits, and compare audio and video timing.

### Frame rate limit

Add `.setMaxFrameRate(30)` to the builder to limit the output to 30 fps. By default,
the compressor keeps all source frames in the selected range. With a limit, it still
keeps the final frame and frames that remain visible for at least one output interval.

### Fast-start-only processing

Use fast-start-only mode to skip compression and move MP4 metadata before its media data.
Target dimensions and other compression settings are not required. Input and output must be
different files.

`Metadata.isFastStartOptimized` reports whether the input already has the required atom order.
Return `null` from the metadata callback to avoid creating an unnecessary output copy. Because
`null` produces `CompressionResult.Cancelled`, track this decision separately from other forms of
cancellation and continue using the input file.

```kotlin
scope.launch {
    var useInput = false
    val result = VideoCompressor.compress(
        context = context,
        input = input,
        output = output,
        onMetadataDecoded = { _, metadata ->
            if (metadata.isFastStartOptimized) {
                useInput = true
                null
            } else {
                CompressionSettings.Builder()
                    .setFastStartOnly(true)
                    .build()
            }
        }
    )

    val processedFile = when {
        useInput -> input
        result == CompressionResult.Success -> output
        else -> null
    }
}
```

If a separate output file is required even when the input is already optimized, always return
fast-start-only settings. The input will then be copied unchanged.

## Compatibility

Minimum Android SDK: VideoCompressor requires a minimum API level of 21.

## What's next?

- Improve logging
- Extend available metadata and encoding settings
- Switch
  to [Asynchronous processing](https://developer.android.com/reference/android/media/MediaCodec#data-processing)
- H.265 (_Maybe?_)

## Credits

[Telegram](https://github.com/DrKLO/Telegram) for Android.

[LightCompressor](https://github.com/AbedElazizShe/LightCompressor) - original library.
