package eu.dracievajko.lenswright

import android.content.Context
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

typealias Cue = Triple<Double, Double, String>

/** The user stopped the transcript. What was written so far stays saved. */
class TranscriptStopped : Exception("stopped")

/**
 * Recordings of any length, part by part, with whichever speech engine the model
 * needs. After each part the caller gets the text so far, so it can show and
 * save it.
 */
object LongTranscriber {
    private val running = AtomicInteger()

    /** While true, nobody may unload the speech model to save memory. */
    val isRunning: Boolean get() = running.get() > 0

    /** Longest part in seconds. Qwen starts a program for every part, so its parts are longer. */
    internal fun partSeconds(qwen: Boolean) = if (qwen) 120 else 30

    /**
     * @param onPart parts done, parts in total, all sentences so far
     * @throws IllegalStateException with the reason when the engine fails
     */
    fun run(
        ctx: Context, modelDir: File, weights: File, samples: FloatArray, language: String, translate: Boolean,
        cancelled: () -> Boolean = { false }, onPart: (Int, Int, List<Cue>) -> Unit = { _, _, _ -> },
    ): List<Cue> {
        val qwen = MiniCpmEngine.findModelFiles(modelDir) != null
        val sherpa = !qwen && SherpaAsrEngine.files(modelDir) != null
        val parts = SpeechChunks.plan(samples, partSeconds(qwen), if (qwen) 15 else 6)
        val cues = ArrayList<Cue>()
        running.incrementAndGet()
        try {
            // Two speech models in memory at once are too much for a phone.
            NativeLock.withLock {
                if (qwen || sherpa) WhisperLib.release()
                if (!sherpa) SherpaAsrEngine.release()
            }
            onPart(0, parts.size, cues)
            for ((index, part) in parts.withIndex()) {
                if (cancelled()) throw TranscriptStopped()
                val sound = samples.copyOfRange(part.first, part.last + 1)
                val offset = part.first / 16000.0
                cues += NativeLock.withLock {
                    when {
                        qwen -> qwen(ctx, modelDir, sound, offset, cancelled)
                        sherpa -> SherpaAsrEngine.transcribe(modelDir, sound, offset)
                        else -> whisper(weights, sound, offset, language, translate)
                    }
                }
                onPart(index + 1, parts.size, cues)
            }
            return cues
        } finally {
            running.decrementAndGet()
        }
    }

    private fun qwen(ctx: Context, dir: File, sound: FloatArray, offset: Double, cancelled: () -> Boolean): List<Cue> {
        val result = MiniCpmEngine.transcribe(ctx, dir, sound, cancelled)
        if (cancelled()) throw TranscriptStopped()
        // A part without speech gives an empty answer; that is not a failure of the recording.
        check(result.ok || result.silent) { result.error.takeLast(1500) }
        return listOf(Cue(offset, offset + sound.size / 16000.0, result.text.trim())).filter { it.third.isNotEmpty() }
    }

    private fun whisper(weights: File, sound: FloatArray, offset: Double, language: String, translate: Boolean): List<Cue> {
        val raw = WhisperLib.transcribeSegments(weights, sound, language, translate, offset)
        check(!raw.startsWith("[error]") && !raw.startsWith("[stub]")) { raw.take(200) }
        return parse(raw)
    }

    /** Lines "start TAB end TAB text" from the native library. */
    internal fun parse(raw: String): List<Cue> = raw.lineSequence().mapNotNull { line ->
        val fields = line.split('\t', limit = 3)
        val start = fields.getOrNull(0)?.toDoubleOrNull() ?: return@mapNotNull null
        val end = fields.getOrNull(1)?.toDoubleOrNull() ?: return@mapNotNull null
        fields.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }?.let { Cue(start, end, it) }
    }.toList()

    fun text(cues: List<Cue>): String = cues.joinToString(" ") { it.third }.trim().replace(Regex(" +"), " ")
}
