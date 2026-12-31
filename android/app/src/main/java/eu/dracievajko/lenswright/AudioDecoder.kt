package eu.dracievajko.lenswright

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
* Audio decoder to 16 kHz, 16-bit mono float PCM array (input for whisper.cpp).
 *
 * Podporuje:
 * 1. Direct WAV parser for 16 kHz 16-bit PCM.
 * 2. Android MediaCodec + MediaExtractor pre M4A, MP3, OGG, FLAC, MP4.
 */
object AudioDecoder {
    @Volatile var lastError: String = ""
    const val TARGET_SAMPLE_RATE = 16000

/** Decode audio bytes to a 16 kHz mono FloatArray in the range [-1.0f, 1.0f]. */
    fun decodeToPcmFloats(audioBytes: ByteArray, tempDir: File): FloatArray {
        if (audioBytes.isEmpty()) {
            lastError = "decode failed"
            return FloatArray(0)
        }

// Try the fast WAV parser first
        if (isWavFormat(audioBytes)) {
            val wavFloats = parseWavToFloats(audioBytes)
            if (wavFloats != null) return wavFloats
        }

// If not WAV or a different sample rate, use Android MediaCodec via a temp file
        val tempFile = File(tempDir, "temp_audio_${System.currentTimeMillis()}.tmp")
        try {
            FileOutputStream(tempFile).use { it.write(audioBytes) }
            return decodeFileWithMediaCodec(tempFile)
        } catch (e: Exception) {
            e.printStackTrace()
            lastError = "decode failed"
            return FloatArray(0)
        } finally {
            tempFile.delete()
        }
    }

    /** Decode an already-saved audio/video file to 16 kHz mono PCM floats. */
    fun decodeFileToPcmFloats(file: File): FloatArray {
        if (!file.isFile || file.length() == 0L) {
            lastError = "empty or missing file"
            return FloatArray(0)
        }
        lastError = ""
        return decodeFileWithMediaCodec(file)
    }

    private fun isWavFormat(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        val riff = String(bytes, 0, 4)
        val wave = String(bytes, 8, 4)
        return riff == "RIFF" && wave == "WAVE"
    }

    private fun parseWavToFloats(bytes: ByteArray): FloatArray? {
        try {
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var pos = 12 // po RIFF WAVE

            var audioFormat = 1
            var numChannels = 1
            var sampleRate = 16000
            var bitsPerSample = 16
            var dataOffset = -1
            var dataSize = 0

            while (pos < bytes.size - 8) {
                val chunkId = String(bytes, pos, 4)
                val chunkSize = buffer.getInt(pos + 4)
                pos += 8

                if (chunkId == "fmt ") {
                    audioFormat = buffer.getShort(pos).toInt()
                    numChannels = buffer.getShort(pos + 2).toInt()
                    sampleRate = buffer.getInt(pos + 4)
                    bitsPerSample = buffer.getShort(pos + 14).toInt()
                } else if (chunkId == "data") {
                    dataOffset = pos
                    dataSize = chunkSize
                    break
                }
                pos += chunkSize
            }

            if (dataOffset == -1 || audioFormat != 1 || bitsPerSample != 16) {
return null // Unsupported WAV shape, fall back to MediaCodec
            }

            val numSamples = dataSize / 2
            val rawShorts = ShortArray(numSamples)
            val pcmBuf = ByteBuffer.wrap(bytes, dataOffset, dataSize).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until numSamples) {
                rawShorts[i] = pcmBuf.short
            }

        // Downmix to mono if stereo
            val monoShorts = if (numChannels > 1) {
                val frames = numSamples / numChannels
                ShortArray(frames) { i ->
                    var sum = 0
                    for (ch in 0 until numChannels) {
                        sum += rawShorts[i * numChannels + ch]
                    }
                    (sum / numChannels).toShort()
                }
            } else {
                rawShorts
            }

// Resample to 16 kHz if the sample rate differs
            val finalShorts = if (sampleRate != TARGET_SAMPLE_RATE) {
                resampleLinear(monoShorts, sampleRate, TARGET_SAMPLE_RATE)
            } else {
                monoShorts
            }

        // Convert short to normalized float [-1.0, 1.0]
            return FloatArray(finalShorts.size) { i -> finalShorts[i] / 32768.0f }
        } catch (e: Exception) {
            return null
        }
    }

    private fun decodeFileWithMediaCodec(file: File): FloatArray {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            }
            if (track == null) {
                lastError = "the file has no sound"
                return FloatArray(0)
            }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME).orEmpty())
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()

            var output = format
            var collector: PcmCollector? = null
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var idle = 0
            // Read until the decoder says it is done: it still holds sound after the last input.
            while (!outputDone) {
                if (!inputDone) {
                    val index = decoder.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val size = extractor.readSampleData(decoder.getInputBuffer(index)!!, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val index = decoder.dequeueOutputBuffer(info, 10_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) output = decoder.outputFormat
                if (index < 0) {
                    // Some decoders never report the end; 5 s without sound is the end.
                    if (inputDone && ++idle > 500) break
                    continue
                }
                idle = 0
                val buffer = decoder.getOutputBuffer(index)
                if (buffer != null && info.size > 0) {
                    val sink = collector ?: PcmCollector(output.number(MediaFormat.KEY_SAMPLE_RATE, TARGET_SAMPLE_RATE), TARGET_SAMPLE_RATE)
                        .also { collector = it }
                    buffer.position(info.offset)
                    buffer.limit(info.offset + info.size)
                    collect(buffer.order(ByteOrder.nativeOrder()), output.number(MediaFormat.KEY_CHANNEL_COUNT, 1),
                        output.number(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT), sink)
                }
                decoder.releaseOutputBuffer(index, false)
                outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            }
            val samples = collector?.toFloats() ?: FloatArray(0)
            if (samples.isEmpty()) lastError = "decode failed"
            return samples
        } catch (e: Exception) {
            // Half a recording must not look like a whole one.
            android.util.Log.w("AudioDecoder", "decode failed", e)
            lastError = "decode failed: ${e.message}"
            return FloatArray(0)
        } finally {
            runCatching { codec?.stop() }
            codec?.release()
            extractor.release()
        }
    }

    private fun MediaFormat.number(key: String, fallback: Int): Int = if (containsKey(key)) getInteger(key) else fallback

    private fun collect(buffer: ByteBuffer, channels: Int, encoding: Int, sink: PcmCollector) {
        val count = channels.coerceAtLeast(1)
        if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            val floats = buffer.asFloatBuffer()
            while (floats.remaining() >= count) {
                var sum = 0f
                repeat(count) { sum += floats.get() }
                sink.add(sum / count)
            }
        } else {
            val shorts = buffer.asShortBuffer()
            while (shorts.remaining() >= count) {
                var sum = 0
                repeat(count) { sum += shorts.get() }
                sink.add(sum / count / 32768f)
            }
        }
    }

    private fun resampleLinear(input: ShortArray, fromRate: Int, toRate: Int): ShortArray {
        if (fromRate == toRate || input.isEmpty()) return input
        val ratio = fromRate.toDouble() / toRate.toDouble()
        val outputSize = (input.size / ratio).toInt()
        val output = ShortArray(outputSize)

        for (i in 0 until outputSize) {
            val srcPos = i * ratio
            val srcIndex = srcPos.toInt()
            val frac = srcPos - srcIndex

            if (srcIndex >= input.size - 1) {
                output[i] = input.last()
            } else {
                val s1 = input[srcIndex]
                val s2 = input[srcIndex + 1]
                output[i] = (s1 + frac * (s2 - s1)).toInt().coerceIn(-32768, 32767).toShort()
            }
        }
        return output
    }
}
