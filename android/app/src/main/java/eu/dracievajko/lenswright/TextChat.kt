package eu.dracievajko.lenswright

import android.content.Context
import java.io.File
import java.io.IOException

/** Text conversations for the API. They use the same engine as the chat in the app. */
object TextChat {
    @Volatile
    private var owned: File? = null

    fun available(ctx: Context) = LocalLlmEngine.available(ctx)

    /** Answers the last of [turns] with the model in [dir]. Blocks; call it from a worker thread. */
    @Synchronized
    fun reply(ctx: Context, dir: File, turns: List<LlmTurn>, maxTokens: Int, temperature: Double?): LlmReply {
        val file = MiniCpmEngine.findModelFiles(dir)?.first
            ?: dir.listFiles()?.firstOrNull { it.name.endsWith(".gguf", true) && !it.name.contains("mmproj", true) }
            ?: throw IOException("no GGUF model in ${dir.name}")
        val settings = LocalLlmSettings.load(ctx)
        if (!LocalLlmEngine.isRunning() || LocalLlmEngine.loadedModel()?.model != file) load(ctx, file, settings.planner)
        val sampling = settings.sampling.copy(
            maxTokens = maxTokens,
            temperature = temperature ?: settings.sampling.temperature,
            // The API returns only the answer; thinking would use up max_tokens unseen.
            thinking = false,
        )
        return LocalLlmEngine.chat(turns, sampling, onToken = {}) ?: throw IOException("the answer was cancelled")
    }

    private fun load(ctx: Context, file: File, prefs: LlmPrefs) {
        LocalLlmEngine.stop()
        val meta = GgufReader.read(file)
        val budget = LlmBudget.probe(ctx)
        val config = LlmPlanner.resolve(budget, meta, prefs)
        val streaming = config.mode == LlmLoadMode.MOE_STREAM
        val estimate = if (streaming) LlmPlanner.estimateMoeStream(budget, meta, config.context, config.batch)
            else LlmPlanner.estimate(meta, config.context, config.batch)
        val verdict = LlmPlanner.classify(budget, meta, estimate, config.mode)
        if (verdict.status.loadBlocked && !streaming && config.mode != LlmLoadMode.LAYER_OFFLOAD) {
            throw IOException("low memory: ${verdict.reasons.joinToString(" ")}")
        }
        val residency = if (!prefs.layerHints) 0 else if (config.mode == LlmLoadMode.LOW_MEMORY) 2 else 1
        LocalLlmEngine.start(ctx, LocalModel(file.name, file.name, file, null), config, meta.layerSpans(), residency)
            ?.let { throw IOException(it) }
        owned = file
    }

    /** Frees the model when it was loaded here; a model opened in the chat screen stays. */
    fun release() {
        val mine = owned ?: return
        owned = null
        if (LocalLlmEngine.loadedModel()?.model == mine) LocalLlmEngine.stop()
    }
}
