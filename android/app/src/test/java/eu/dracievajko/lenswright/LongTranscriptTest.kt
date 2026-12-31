package eu.dracievajko.lenswright

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LongTranscriptTest {
    private fun tone(seconds: Double) = FloatArray((seconds * 16000).toInt()) { if (it % 2 == 0) 0.5f else -0.5f }

    @Test
    fun partsCoverTheWholeRecordingWithoutGaps() {
        val samples = tone(1227.0)
        val parts = SpeechChunks.plan(samples, 30, 6)
        assertEquals(0, parts.first().first)
        assertEquals(samples.size - 1, parts.last().last)
        parts.zipWithNext { a, b -> assertEquals(a.last + 1, b.first) }
        assertTrue(parts.all { it.last - it.first < 30 * 16000 })
    }

    @Test
    fun aCutFallsIntoThePause() {
        val samples = tone(40.0)
        for (i in 26 * 16000 until 27 * 16000) samples[i] = 0f
        val cut = SpeechChunks.plan(samples, 30, 6).first().last / 16000.0
        assertTrue("cut at $cut", cut in 26.0..27.0)
    }

    @Test
    fun shortAndEmptyRecordings() {
        assertEquals(listOf(0 until 16000), SpeechChunks.plan(tone(1.0), 30, 6))
        assertTrue(SpeechChunks.plan(FloatArray(0), 30, 6).isEmpty())
    }

    @Test
    fun soundKeepsItsLengthAndLevelAtEveryRate() {
        for (rate in listOf(8000, 16000, 22050, 44100, 48000)) {
            val collector = PcmCollector(rate)
            repeat(rate * 3) { collector.add(0.25f) }
            val result = collector.toFloats()
            assertEquals("$rate", 48000.0, result.size.toDouble(), 4.0)
            assertTrue("$rate", result.all { kotlin.math.abs(it - 0.25f) < 0.001f })
        }
    }

    @Test
    fun longRecordingFitsIntoMemory() {
        val collector = PcmCollector(48000)
        repeat(48000 * 60 * 20) { collector.add(0.1f) }
        assertEquals(16000.0 * 60 * 20, collector.toFloats().size.toDouble(), 4.0)
    }

    @Test
    fun linesOfTheNativeLibrary() {
        assertEquals(listOf(Cue(30.0, 32.5, "Dobrý deň")), LongTranscriber.parse("30.0\t32.5\tDobrý deň\nnonsense\n1\t2\t \n"))
        assertEquals("a b", LongTranscriber.text(listOf(Cue(0.0, 1.0, "a "), Cue(1.0, 2.0, "b"))))
    }

    @Test
    fun everyFormatLeavesAFile() {
        for (format in listOf("txt", "md", "srt", "vtt", "json", "both")) assertFalse(format, AudioOutputResolver.files(format).isEmpty())
        assertEquals(listOf("txt", "srt"), AudioOutputResolver.files("both"))
    }

    @Test
    fun aRunningTranscriptCanBeStoppedOnce() {
        val job = AudioJob("asr-test", "a.mp4")
        AudioJobs.add(job)
        assertTrue(AudioJobs.cancel("asr-test"))
        assertTrue(job.cancel)
        job.state = "cancelled"
        assertFalse(AudioJobs.cancel("asr-test"))
        assertNull(AudioJobs["asr-unknown"])
    }

    @Test
    fun qwenDoesNotKnowSlovak() {
        assertFalse(SpeechLanguages.knows("qwen3-asr-1.7b", "sk"))
        assertTrue(SpeechLanguages.knows("qwen3-asr-1.7b", "cs"))
        assertTrue(SpeechLanguages.knows("whisper-large-v3-turbo", "sk"))
    }

    @Test
    fun oldProcessorsGetThePlainProgram() {
        assertTrue(MiniCpmEngine.supportsV82("Features\t: fp asimd fphp asimdhp cpuid asimddp sve2 i8mm"))
        assertFalse(MiniCpmEngine.supportsV82("Features\t: fp asimd evtstrm aes pmull sha1 sha2 crc32"))
        assertFalse(MiniCpmEngine.supportsV82(""))
    }
}
