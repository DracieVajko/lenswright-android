package eu.dracievajko.lenswright

import java.io.File

/** Argument construction for stable-diffusion.cpp. Pure and testable. */
object SdArgs {
    private fun isLcm(model: File) = "lcm" in model.name.lowercase()

    /** Models trained to finish in a few steps. More steps only waste time. */
    fun isFast(model: File): Boolean = isLcm(model) || "turbo" in model.name.lowercase()

    fun txt2img(
        model: File,
        prompt: String,
        negative: String,
        out: File,
        width: Int,
        height: Int,
        steps: Int,
        cfgScale: Float,
        seed: Long,
        threads: Int = 0,
    ): List<String> = buildList {
        add("-m"); add(model.absolutePath)
        add("-p"); add(prompt)
        if (negative.isNotBlank()) {
            add("-n"); add(negative)
        }
        add("-o"); add(out.absolutePath)
        add("-W"); add(width.toString())
        add("-H"); add(height.toString())
        add("--steps"); add(steps.toString())
        add("--cfg-scale"); add(cfgScale.toString())
        add("--seed"); add(seed.toString())
        // Consistency models need their own sampler; with the default one they stay blurred.
        if (isLcm(model)) { add("--sampling-method"); add("lcm") }
        // Decoding the picture in tiles keeps the peak memory low.
        add("--vae-tiling")
        if (threads > 0) { add("--threads"); add(threads.toString()) }
    }
}
