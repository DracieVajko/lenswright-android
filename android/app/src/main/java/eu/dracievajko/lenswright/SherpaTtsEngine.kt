package eu.dracievajko.lenswright

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsZipVoiceModelConfig
import java.io.File

/**
 * Neural on-device TTS and zero-shot voice cloning through sherpa-onnx
 * (bundled as libs/sherpa-onnx-2.0.4.aar, static onnxruntime build).
 *
 * Supported model families (detected from the extracted files):
 *  - Supertonic 3 int8: duration_predictor + text_encoder + vector_estimator +
 *    vocoder + tts.json + unicode_indexer.bin + voice.bin. 10 speakers, 31
 *    languages including Slovak (sk), Czech (cs), English (en), German (de).
 *  - ZipVoice distill int8: encoder/decoder + tokens + lexicon (+ vocos vocoder
 *    and lexicon-en-us.txt). Zero-shot voice cloning (English/Chinese text)
 *    from a short reference clip + its transcript.
 *  - Kokoro: model + voices.bin + tokens + espeak-ng-data. English voices.
 *  - VITS: one .onnx + tokens, sometimes a lexicon. One language per model. Not Piper, it needs espeak.
 */
object SherpaTtsEngine {
    private const val TAG = "SherpaTts"

    /** Supertonic 3 language codes (README: 31 languages). */
    val SUPERTONIC_LANGS = setOf(
        "ar", "bg", "cs", "da", "de", "el", "en", "es", "et", "fi", "fr",
        "hi", "hr", "hu", "id", "it", "ja", "ko", "lt", "lv", "nl", "pl",
        "pt", "ro", "ru", "sk", "sl", "sv", "tr", "uk", "vi",
    )

    /** Supertonic 3 voice names matching speaker ids 0..9 (voice.bin order). */
    val SUPERTONIC_VOICE_NAMES = listOf(
        "Female 1", "Female 2", "Female 3", "Female 4", "Female 5",
        "Male 1", "Male 2", "Male 3", "Male 4", "Male 5",
    )

    /** English voices of Kokoro multi-lang v1.0 in voices.bin order (speakers 0..27). */
    val KOKORO_VOICES = listOf(
        "af_alloy", "af_aoede", "af_bella", "af_heart", "af_jessica", "af_kore", "af_nicole",
        "af_nova", "af_river", "af_sarah", "af_sky", "am_adam", "am_echo", "am_eric",
        "am_fenrir", "am_liam", "am_michael", "am_onyx", "am_puck", "am_santa", "bf_alice",
        "bf_emma", "bf_isabella", "bf_lily", "bm_daniel", "bm_fable", "bm_george", "bm_lewis",
    )

    /** A voice the user can pick: speaker id, name and two-letter language ("multi" = many). */
    data class Voice(val sid: Int, val name: String, val language: String)

    /** The voices of an installed model; empty when it needs a recording (voice cloning). */
    fun voices(dir: File, title: String): List<Voice> = when (modelKind(dir)) {
        "supertonic" -> SUPERTONIC_VOICE_NAMES.mapIndexed { sid, name -> Voice(sid, "Supertonic · $name", "multi") }
        "kokoro" ->
            if (File(dir, "lexicon-us-en.txt").isFile) KOKORO_VOICES.mapIndexed { sid, name ->
                val accent = if (name[0] == 'b') "UK" else "US"
                Voice(sid, "Kokoro · ${name.substringAfter('_').replaceFirstChar { it.uppercase() }} ($accent)", "en")
            } else listOf(Voice(0, title, "en"))
        "vits" -> listOf(Voice(0, title, vitsLanguage(dir)))
        else -> emptyList()
    }

    /** Piper names its weights by locale: "sk_SK-lili-medium.onnx" -> "sk". */
    fun vitsLanguage(dir: File): String = weights(dir)?.name
        ?.let { Regex("^([a-z]{2})_[A-Z]{2}-").find(it) }?.groupValues?.get(1) ?: "multi"

    private fun weights(dir: File): File? = dir.listFiles().orEmpty()
        .filter { it.isFile && it.extension.equals("onnx", true) }.sortedBy { it.name }
        .let { all -> all.firstOrNull { "int8" in it.name } ?: all.firstOrNull() }

    @Volatile private var engine: OfflineTts? = null
    @Volatile private var loadedId: String = ""
    @Volatile private var loadedDir: String = ""
    @Volatile private var loadedKind: String = ""
    @Volatile var lastError: String = ""

    fun isReadyFor(modelId: String, dir: File): Boolean {
        val e = engine ?: return false
        return e.config != null && loadedId == modelId && loadedDir == dir.absolutePath
    }

    fun isLoaded(): Boolean = engine != null

    /** "supertonic" | "zipvoice" | "kokoro" | "vits" | "" from the files present in a model dir. */
    fun modelKind(dir: File): String {
        fun f(n: String) = File(dir, n).isFile
        return when {
            f("tts.json") && f("duration_predictor.int8.onnx") && f("vector_estimator.int8.onnx") -> "supertonic"
            f("encoder.int8.onnx") && f("decoder.int8.onnx") && f("tokens.txt") -> "zipvoice"
            f("voices.bin") && f("tokens.txt") && weights(dir) != null -> "kokoro"
            // A transducer (speech to text) also has tokens.txt, but several networks.
            f("tokens.txt") && dir.listFiles().orEmpty().count { it.extension == "onnx" } == 1 -> "vits"
            else -> ""
        }
    }

    @Synchronized
    fun init(ctx: Context, modelId: String, dir: File): Boolean {
        lastError = ""
        if (isReadyFor(modelId, dir)) return true
        release()
        val kind = modelKind(dir)
        if (kind.isEmpty()) {
            lastError = "no supported TTS model files in ${dir.absolutePath}"
            return false
        }
        return try {
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
            fun path(n: String) = File(dir, n).absolutePath
            val modelConfig = when (kind) {
                "supertonic" -> OfflineTtsModelConfig(
                    supertonic = OfflineTtsSupertonicModelConfig(
                        durationPredictor = path("duration_predictor.int8.onnx"),
                        textEncoder = path("text_encoder.int8.onnx"),
                        vectorEstimator = path("vector_estimator.int8.onnx"),
                        vocoder = path("vocoder.int8.onnx"),
                        ttsJson = path("tts.json"),
                        unicodeIndexer = path("unicode_indexer.bin"),
                        voiceStyle = path("voice.bin"),
                    ),
                    numThreads = threads,
                    debug = false,
                    provider = "cpu",
                )
                "zipvoice" -> {
                    val lex = listOf(File(dir, "lexicon.txt"), File(dir, "lexicon-en-us.txt"))
                        .filter { it.isFile }
                        .joinToString(",") { it.absolutePath }
                    OfflineTtsModelConfig(
                        zipvoice = OfflineTtsZipVoiceModelConfig(
                            tokens = path("tokens.txt"),
                            encoder = path("encoder.int8.onnx"),
                            decoder = path("decoder.int8.onnx"),
                            vocoder = path("vocos_24khz.onnx"),
                            lexicon = lex,
                        ),
                        numThreads = threads,
                        debug = false,
                        provider = "cpu",
                    )
                }
                "kokoro" -> OfflineTtsModelConfig(
                    kokoro = OfflineTtsKokoroModelConfig(
                        model = weights(dir)!!.absolutePath,
                        voices = path("voices.bin"),
                        tokens = path("tokens.txt"),
                        dataDir = path("espeak-ng-data"),
                        lexicon = listOf("lexicon-us-en.txt", "lexicon-zh.txt").map { File(dir, it) }
                            .filter { it.isFile }.joinToString(",") { it.absolutePath },
                    ),
                    numThreads = threads,
                    provider = "cpu",
                )
                "vits" -> if (File(dir, "espeak-ng-data").isDirectory && !File(dir, "lexicon.txt").isFile) {
                    // sherpa-onnx 2 no longer contains espeak, which turns text into sounds for Piper.
                    throw IllegalArgumentException("Piper voices need espeak, which is not part of this app. Use Supertonic or Kokoro.")
                } else OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = weights(dir)!!.absolutePath,
                        lexicon = File(dir, "lexicon.txt").takeIf { it.isFile }?.absolutePath.orEmpty(),
                        tokens = path("tokens.txt"),
                        dataDir = File(dir, "espeak-ng-data").takeIf { it.isDirectory }?.absolutePath.orEmpty(),
                    ),
                    numThreads = threads,
                    provider = "cpu",
                )
                else -> OfflineTtsModelConfig(numThreads = threads)
            }
            val config = OfflineTtsConfig(model = modelConfig)
            // null AssetManager: all model paths are absolute filesystem paths.
            val e = OfflineTts(null, config)
            engine = e
            loadedId = modelId
            loadedDir = dir.absolutePath
            loadedKind = kind
            Log.i(TAG, "TTS ready: $modelId ($kind) sr=${e.sampleRate()} speakers=${e.numSpeakers()}")
            true
        } catch (t: Throwable) {
            lastError = "init failed: ${t.message ?: t.javaClass.simpleName}"
            Log.e(TAG, lastError, t)
            engine = null
            loadedId = ""
            loadedDir = ""
            loadedKind = ""
            false
        }
    }

    @Synchronized
    fun release() {
        try { engine?.release() } catch (_: Throwable) { /* cleanup */ }
        engine = null
        loadedId = ""
        loadedDir = ""
        loadedKind = ""
    }

    /**
     * Synthesize [text] to WAV bytes (PCM16 mono).
     *
     * @param sid speaker id (Supertonic 0..9)
     * @param speed 0.5..2.0 (also used for emotion presets)
     * @param language two-letter code (Supertonic 31 languages; default "en")
     * @param referenceAudio mono float samples for ZipVoice cloning
     * @param referenceSampleRate sample rate of referenceAudio
     * @param referenceText transcript of the reference clip (cloning quality)
     * @return WAV bytes or null (see lastError)
     */
    @Synchronized
    fun synthesize(
        modelId: String,
        dir: File,
        text: String,
        sid: Int = 0,
        speed: Float = 1.0f,
        language: String = "en",
        referenceAudio: FloatArray? = null,
        referenceSampleRate: Int = 0,
        referenceText: String? = null,
    ): ByteArray? {
        lastError = ""
        val e = engine
        if (e == null || loadedId != modelId || loadedDir != dir.absolutePath) {
            lastError = "TTS engine not initialized for $modelId"
            return null
        }
        if (text.isBlank()) {
            lastError = "empty text"
            return null
        }
        val kind = loadedKind
        val rate = speed.coerceIn(0.5f, 2.0f)
        return try {
            val audio = when (kind) {
                "supertonic" -> {
                    val lang = language.trim().lowercase().take(2)
                    val useLang = if (lang in SUPERTONIC_LANGS) lang else "en"
                    val speakers = e.numSpeakers().coerceAtLeast(1)
                    val useSid = sid.coerceIn(0, speakers - 1)
                    val gen = GenerationConfig(
                        sid = useSid,
                        speed = rate,
                        numSteps = 8,
                        extra = mapOf("lang" to useLang),
                    )
                    e.generateWithConfig(text, gen)
                }
                "zipvoice" -> {
                    val ref = referenceAudio
                    if (ref == null || ref.isEmpty()) {
                        lastError = "ZipVoice needs reference audio (clone a voice profile first, or pass voice_id)"
                        return null
                    }
                    val refText = referenceText.orEmpty()
                    if (refText.isBlank()) {
                        lastError = "ZipVoice needs a reference transcript (reference_text)"
                        return null
                    }
                    val gen = GenerationConfig(
                        sid = 0,
                        speed = rate,
                        numSteps = 4,
                        referenceAudio = ref,
                        referenceSampleRate = referenceSampleRate.coerceAtLeast(1),
                        referenceText = refText,
                        extra = mapOf("min_char_in_sentence" to "30"),
                    )
                    e.generateWithConfig(text, gen)
                }
                "kokoro", "vits" -> e.generate(text, sid.coerceIn(0, e.numSpeakers().coerceAtLeast(1) - 1), rate)
                else -> {
                    lastError = "unsupported TTS engine kind: $kind"
                    return null
                }
            }
            if (audio.samples.isEmpty()) {
                lastError = "model produced empty audio"
                return null
            }
            PcmWav.encode(audio.samples, audio.sampleRate)
        } catch (t: Throwable) {
            lastError = "synthesis failed: ${t.message ?: t.javaClass.simpleName}"
            Log.e(TAG, lastError, t)
            null
        }
    }
}
