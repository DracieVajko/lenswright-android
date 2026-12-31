package eu.dracievajko.lenswright

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit

data class MiniCpmResult(
    val ok: Boolean,
    val text: String,
    val error: String,
    val elapsedMs: Long,
    val maxTokens: Int = 0,
    /** llama.cpp's own decode number, parsed from the log when present. */
    val decodeTps: Double? = null,
    /** The program ended well but had nothing to say, e.g. a recording without speech. */
    val silent: Boolean = false,
)

/**
 * OpenBMB MiniCPM-V 4.7 35B-A3B through `llama.cpp-omni` (LES).
 *
 * This is deliberately a separate engine from [SmolVlmEngine]: the LCO GGUF
 * layout (expert-major routed experts + `les.moe.descriptor`) cannot be read by
 * standard llama.cpp, and the 35B model is an optional 16.6 GB download.
 */
object MiniCpmEngine {
    const val BINARY = "libllamomni.so"

    /** The same program for processors with dot product and FP16 instructions (most phones since 2018). */
    private const val BINARY_V82 = "libllamomni_v82.so"

    private val modernCpu: Boolean by lazy {
        val features = runCatching {
            File("/proc/cpuinfo").useLines { lines -> lines.firstOrNull { it.startsWith("Features") } }
        }.getOrNull().orEmpty()
        supportsV82(features)
    }

    /** An unsupported instruction ends the program, so both features must be listed. */
    internal fun supportsV82(features: String): Boolean =
        features.substringAfter(':').split(' ').containsAll(listOf("asimddp", "asimdhp", "fphp"))
    const val TIMEOUT_SECONDS = 30L * 60

    private val SLOT_BANK_ERROR = Regex(
        "MoE experts path and slot bank size must be set together")

    fun binary(ctx: Context): File? =
        File(ctx.applicationInfo.nativeLibraryDir, BINARY_V82).takeIf { modernCpu && it.isFile } ?:
        RuntimePackManager.file(ctx, "llama-cpp", BINARY)
            ?: File(ctx.applicationInfo.nativeLibraryDir, BINARY).takeIf { it.isFile }

    fun status(ctx: Context): Map<String, Any?> {
        val bin = binary(ctx)
        val models = runCatching { installedModels(ctx) }.getOrElse { emptyList() }
        return linkedMapOf(
            "available" to (bin != null),
            "path" to (bin?.absolutePath ?: ""),
            "engine" to "llama.cpp-omni (LES)",
            "model_format" to "LCO GGUF (expert-major) + mmproj",
            "models" to models,
            "note" to if (bin == null) {
                "Build with android/tools/build_llama_omni.ps1"
            } else {
                "MiniCPM-V 4.7 35B-A3B; needs the LCO Q3_gud GGUF and mmproj."
            },
        )
    }

    /** Model folders that contain both the LCO GGUF and an mmproj. */
    fun installedModels(ctx: Context): List<Map<String, Any?>> {
        val root = ModelDownloader(ctx).modelsDir()
        return root.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { dir ->
                val pair = findModelFiles(dir) ?: return@mapNotNull null
                linkedMapOf(
                    "id" to dir.name,
                    "model" to pair.first.absolutePath,
                    "mmproj" to pair.second.absolutePath,
                    "model_mb" to pair.first.length() / (1024 * 1024),
                    "mmproj_mb" to pair.second.length() / (1024 * 1024),
                )
            }
            ?.sortedBy { it["id"] as String }
            ?: emptyList()
    }

    fun findModelFiles(dir: File): Pair<File, File>? {
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        val model = files.firstOrNull {
            it.name.endsWith(".gguf", ignoreCase = true) &&
                (it.name.startsWith("LCO-", ignoreCase = true) ||
                    it.name.contains("q3gud", ignoreCase = true) ||
                    it.name.contains("les", ignoreCase = true))
        } ?: files.filter {
            it.name.endsWith(".gguf", ignoreCase = true) &&
                !it.name.contains("mmproj", ignoreCase = true)
        }.maxByOrNull { it.length() }
        // The OCR 1.0 bundle has `mmproj-model-f16-4x.gguf`; it is not
        // interchangeable with the chat projector. Prefer the exact chat file.
        val mmprojs = files.filter {
            it.name.contains("mmproj", ignoreCase = true) &&
                it.name.endsWith(".gguf", ignoreCase = true)
        }
        val mmproj = mmprojs.firstOrNull {
            it.name.equals("mmproj-model-f16.gguf", ignoreCase = true)
        } ?: mmprojs.firstOrNull { !it.name.contains("4x", ignoreCase = true) }
            ?: mmprojs.firstOrNull()
        return if (model != null && mmproj != null) model to mmproj else null
    }

    /** Speech to text with an audio model (Qwen3-ASR): GGUF + audio projector.
     * One part of a recording, see [LongTranscriber]; a long one would be cut off at the token limit. */
    fun transcribe(ctx: Context, modelDir: File, samples: FloatArray, cancelled: () -> Boolean = { false }): MiniCpmResult {
        val wav = File(ctx.cacheDir, "asr-${System.nanoTime()}.wav")
        try {
            wav.writeBytes(PcmWav.wav16k(samples))
            return generate(
                ctx, modelDir,
                prompt = "Transcribe the audio.",
                maxTokens = 2048,
                slots = 0,
                context = 8192,
                threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6),
                temperature = 0f,
                audio = wav,
                cancelled = cancelled,
            ).let { it.copy(text = transcript(it.text)) }
        } finally {
            wav.delete()
        }
    }

    /** Qwen3-ASR starts its answer with "language English<asr_text>". */
    internal fun transcript(raw: String): String = raw.substringAfter("<asr_text>").removeSuffix("</asr_text>").trim()

    @Synchronized
    fun generate(
        ctx: Context,
        modelDir: File,
        prompt: String,
        maxTokens: Int = 256,
        slots: Int = MiniCpmArgs.DEFAULT_SLOTS,
        context: Int = MiniCpmArgs.DEFAULT_CONTEXT,
        threads: Int = MiniCpmArgs.DEFAULT_THREADS,
        temperature: Float = 0.2f,
        depth: Int = 1,
        image: File? = null,
        audio: File? = null,
        cancelled: () -> Boolean = { false },
    ): MiniCpmResult {
        val started = System.currentTimeMillis()
        val bin = binary(ctx)
            ?: return MiniCpmResult(false, "", "libllamomni.so is not bundled", 0)
        val pair = findModelFiles(modelDir)
            ?: return MiniCpmResult(
                false, "",
                "missing LCO GGUF or mmproj in ${modelDir.absolutePath}",
                System.currentTimeMillis() - started,
            )
        // Only a mixture-of-experts model has experts to put into slots.
        val moe = runCatching { GgufReader.read(pair.first).isMoe }.getOrDefault(true)
        val first = runOnce(
            ctx, bin, pair, prompt, maxTokens, if (moe) slots else 0, context, threads,
            temperature, depth, image, audio, started, cancelled,
        )
        // Dense models refuse a slot bank. Retry once without it; the failed
        // load costs a second, not a generation.
        if (!first.ok && slots > 0 &&
            SLOT_BANK_ERROR.containsMatchIn(first.error)
        ) {
            return runOnce(
                ctx, bin, pair, prompt, maxTokens, 0, context, threads,
                temperature, depth, image, audio, started, cancelled,
            )
        }
        return first
    }

    private fun runOnce(
        ctx: Context,
        bin: File,
        pair: Pair<File, File>,
        prompt: String,
        maxTokens: Int,
        slots: Int,
        context: Int,
        threads: Int,
        temperature: Float,
        depth: Int,
        image: File?,
        audio: File?,
        started: Long,
        cancelled: () -> Boolean,
    ): MiniCpmResult {
        val log = File(ctx.cacheDir, "les-${System.nanoTime()}.log")
        val args = MiniCpmArgs.chat(
            model = pair.first,
            mmproj = pair.second,
            prompt = prompt,
            maxTokens = maxTokens,
            slots = slots,
            context = context,
            threads = threads,
            temperature = temperature,
            logFile = log,
            image = image,
            audio = audio,
        )
        val stderrFile = File(ctx.cacheDir, "les-${System.nanoTime()}.err")
        val process = try {
            ProcessBuilder(listOf(bin.absolutePath) + args)
                // stdout carries the answer; stderr carries llama.cpp logs
                // (and the same lines go to --log-file). Do not mix them.
                .redirectError(stderrFile)
                .apply { environment().putAll(MiniCpmArgs.environment(depth)) }
                .start()
        } catch (e: Exception) {
            return MiniCpmResult(
                false, "", "could not start llama.cpp-omni: ${e.message}",
                System.currentTimeMillis() - started,
            )
        }
        val chat = image == null && audio == null
        try {
            process.outputStream.use { if (chat) it.write(MiniCpmArgs.question(prompt).toByteArray()) }
        } catch (_: Exception) {
            // The program ended early; its exit code says why.
        }
        val output = StringBuilder()
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().use { output.append(it.readText()) }
            } catch (_: Exception) {
                // process was killed
            }
        }.apply { isDaemon = true; start() }
        val deadline = started + TIMEOUT_SECONDS * 1000
        var finished = false
        while (!finished && !cancelled() && System.currentTimeMillis() < deadline) {
            finished = process.waitFor(500, TimeUnit.MILLISECONDS)
        }
        val elapsed = System.currentTimeMillis() - started
        if (!finished) {
            process.destroyForcibly()
            reader.join(2000)
            stderrFile.delete()
            log.delete()
            return MiniCpmResult(false, "", if (cancelled()) "stopped" else "timed out after ${TIMEOUT_SECONDS}s", elapsed)
        }
        reader.join(3000)
        val cleaned = cleanOutput(if (chat) chatAnswer(output.toString()) else output.toString(), prompt)
        val logText = if (log.isFile) log.readText() else ""
        val logTail = logText.takeLast(1200)
        val stderrTail = if (stderrFile.isFile) stderrFile.readText().takeLast(600) else ""
        stderrFile.delete()
        val decodeTps = parseDecodeTps(logText)
        log.delete()
        return if (process.exitValue() == 0 && cleaned.isNotBlank()) {
            MiniCpmResult(true, cleaned, "", elapsed, maxTokens, decodeTps)
        } else {
            MiniCpmResult(
                false, cleaned,
                "llama.cpp-omni exit ${process.exitValue()}: " +
                    listOf(logTail, stderrTail).filter { it.isNotBlank() }.joinToString(" | "),
                elapsed,
                silent = process.exitValue() == 0,
            )
        }
    }

    /**
     * llama.cpp prints prompt eval and decode ("eval time") rates. The last
     * "tokens per second" in the log is the decode rate, which is the number
     * worth reporting; the earlier one is prompt processing.
     */
    internal fun parseDecodeTps(log: String): Double? =
        Regex("([0-9]+(?:\\.[0-9]+)?) tokens per second")
            .findAll(log)
            .lastOrNull()
            ?.groupValues?.getOrNull(1)
            ?.toDoubleOrNull()

    /** The answer between the first and the last "> " of a conversation with one question. */
    internal fun chatAnswer(raw: String): String {
        val text = raw.replace("\r", "")
        val start = text.indexOf("\n> ")
        if (start < 0) return text
        return text.substring(start + 3).trimEnd().removeSuffix("\n>").trim()
    }

    /** llama.cpp writes logs to the log file; keep stdout clean anyway. */
    internal fun cleanOutput(raw: String, prompt: String): String {
        var text = raw.replace(Regex("\u001B\\[[;\\d]*m"), "")
        // Conversation mode echoes `user\n<prompt>\nassistant\n<answer>`.
        val assistant = Regex("(?m)^assistant\\s*$").findAll(text).lastOrNull()
        if (assistant != null) {
            text = text.substring(assistant.range.last + 1)
        }
        val hadAssistant = assistant != null
        // Drop the interactive-mode footer.
        text = text.replace(Regex("(?m)^> EOF.*$"), "")
        // MiniCPM-V 4.7 1B reasons by default and wraps it in <think>…</think>.
        // The 35B LCO template emits an empty block. Hide the scratchpad.
        text = text.replace(Regex("(?s)<think>.*?</think>"), "")
        // Completion mode echoes the prompt; strip it only when the rest is a
        // real answer. After an assistant marker the answer may legitimately
        // start with the prompt words.
        if (!hadAssistant && prompt.isNotBlank()) {
            text = text.trimStart()
            val rest = text.removePrefix(prompt)
            if (rest != text && rest.trim().isNotEmpty()) text = rest
        }
        return text.trim()
    }
}
