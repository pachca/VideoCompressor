package com.primaverahq.videocompressor

import androidx.test.platform.app.InstrumentationRegistry
import com.primaverahq.videocompressor.settings.CompressionSettings
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Device half of the packet and waveform checks in src/androidTest/audio_trim.py. */
class AudioTrimTest {
    @Test
    fun compressFixture() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("trimStart"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val input = File(context.cacheDir, "tones.mp4")
        val output = File(context.cacheDir, "export.mp4")
        output.delete()
        val start = args.getString("trimStart")!!.toLong()
        val end = args.getString("trimEnd")!!.toLong()
        val result = runBlocking {
            VideoCompressor.compress(context, input, output) { _, _ ->
                CompressionSettings.Builder()
                    .setTargetSize(640, 360)
                    .setBitrate(1_200_000)
                    .setFastStart(args.getString("fastStart").toBoolean())
                    .apply { if (start >= 0) setTrimRange(start, end) }
                    .build()
            }
        }
        if (args.getString("expectError").toBoolean()) {
            check(result is CompressionResult.Error && !output.exists())
            check(result.error.message.orEmpty().contains("Cannot trim audio"))
            return
        }
        if (result is CompressionResult.Error) throw result.error
        check(result == CompressionResult.Success)
    }
}
