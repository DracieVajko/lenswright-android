package eu.dracievajko.lenswright

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File

/**
 * Speech to text with NeMo transducer models (NVIDIA Parakeet) through the
 * bundled sherpa-onnx. A model is an encoder, a decoder, a joiner and tokens.txt.
 */
object SherpaAsrEngine {
    data class Files(val encoder: File, val decoder: File, val joiner: File, val tokens: File)

    private var recognizer: OfflineRecognizer? = null
    private var loaded: File? = null

    /** The model files in [dir], INT8 before full precision; null when it is not such a model. */
    fun files(dir: File): Files? {
        val all = dir.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }
        fun part(name: String) = all.filter { it.name.startsWith(name) && it.extension == "onnx" }
            .let { found -> found.firstOrNull { "int8" in it.name } ?: found.firstOrNull() }
        return Files(part("encoder") ?: return null, part("decoder") ?: return null, part("joiner") ?: return null,
            all.firstOrNull { it.name == "tokens.txt" } ?: return null)
    }

    /** Sentences of 16 kHz mono [samples] as start, end (seconds) and text. */
    @Synchronized
    fun transcribe(dir: File, samples: FloatArray, offset: Double): List<Triple<Double, Double, String>> {
        val engine = load(dir)
        val stream = engine.createStream()
        try {
            stream.acceptWaveform(samples, 16000)
            engine.decode(stream)
            val result = engine.getResult(stream)
            val length = samples.size / 16000.0
            return sentences(result.tokens.toList(), result.timestamps.toList(), length)
                .ifEmpty { listOf(Triple(0.0, length, result.text.trim())).filter { it.third.isNotEmpty() } }
                .map { Triple(it.first + offset, it.second + offset, it.third) }
        } finally {
            stream.release()
        }
    }

    /** Groups word pieces into sentences; a very long sentence is cut at a word. */
    internal fun sentences(tokens: List<String>, times: List<Float>, length: Double): List<Triple<Double, Double, String>> {
        if (tokens.isEmpty() || tokens.size != times.size) return emptyList()
        val out = ArrayList<Triple<Double, Double, String>>()
        val text = StringBuilder()
        var start = 0.0
        fun close(end: Double) {
            if (text.isNotBlank()) out += Triple(start, end, text.toString().trim())
            text.clear()
        }
        for (i in tokens.indices) {
            val piece = tokens[i].replace('\u2581', ' ')
            val time = times[i].toDouble()
            if (text.isNotEmpty() && piece.startsWith(" ") && (text.last() in ".?!" || time - start > 8.0)) close(time)
            if (text.isEmpty()) start = time
            text.append(piece)
        }
        close(length)
        return out
    }

    private fun load(dir: File): OfflineRecognizer {
        recognizer?.takeIf { loaded == dir }?.let { return it }
        release()
        val f = files(dir) ?: throw IllegalStateException("encoder, decoder, joiner or tokens.txt is missing in ${dir.name}")
        return OfflineRecognizer(null, OfflineRecognizerConfig(
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = f.encoder.absolutePath, decoder = f.decoder.absolutePath, joiner = f.joiner.absolutePath),
                tokens = f.tokens.absolutePath,
                modelType = "nemo_transducer",
                numThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
            ),
        )).also { recognizer = it; loaded = dir }
    }

    @Synchronized
    fun release() {
        recognizer?.release()
        recognizer = null
        loaded = null
    }
}
