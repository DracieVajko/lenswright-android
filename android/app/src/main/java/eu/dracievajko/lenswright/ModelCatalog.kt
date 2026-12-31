package eu.dracievajko.lenswright

import java.util.Locale

/**
* Model catalog — the single source of truth for Android.
 *
* Rule: every URL is verified (HTTP 200 + Content-Length) and every model
* has an exact file list. Directory-style HF repos (e.g. LCM-Dreamshaper
* ONNX) are downloaded file by file, not as a "directory URL" — that was the
* reason the DreamShaper download failed before.
 *
* `engine` says what can actually run the model:
*  - whisper.cpp  → local transcription (JNI, works)
*  - onnxruntime  → local inference (engine in progress; weights downloadable)
*  - vulkan-ncnn  → Real-ESRGAN (weights downloadable; engine in progress)
*  - llama.cpp    → VLM runtime not bundled yet (experimental on-device)
 */
data class ModelFile(
    val path: String,
    val url: String,
    val sizeMb: Long,
    val sha256: String = "",
)

data class ModelAsset(
    val id: String,
    val kind: String, // audio | image | upscale | vlm | ocr | custom
    val label: String,
    val files: List<ModelFile>,
    val engine: String = "",
    val note: String = "",
    /** Explicit runtime availability for this asset; null = derive from engine. */
    val runtimeAvailable: Boolean? = null,
    val custom: Boolean = false,
    /** Verified quantization label; `unknown` when it was not checked. */
    val quant: String = "unknown",
    /** Container/packaging format, e.g. gguf, onnx, ncnn, litertlm. */
    val format: String = "",
) {
    /** Model-first title for lists, never a repository URL or a note. */
    val title: String get() = ModelCatalog.prettyName(id)

    val sizeMb: Long get() = files.sumOf { it.sizeMb }

/** First URL — backward compatibility with the UI and API (`has_source`). */
    val url: String get() = files.firstOrNull()?.url ?: ""

/** SHA-256 of the first file (legacy API field). */
    val sha256: String get() = files.firstOrNull()?.sha256 ?: ""

    val hasSource: Boolean get() = files.isNotEmpty()

/** True if the model can run directly on the phone right now. */
    val runsOnDevice: Boolean get() = runtimeAvailable ?: (engine != "llama.cpp")
}

object ModelCatalog {
    private const val Z_IMAGE_NOTE =
        "runtime_pending: these are the diffusion weights only. Z-Image also needs the Qwen3-4B " +
            "text encoder and the FLUX VAE, so it cannot generate images on the phone yet."

    private const val WHISPER = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main"

    private fun ggml(name: String, sizeMb: Long, sha: String = ""): ModelFile =
        ModelFile("ggml-$name.bin", "$WHISPER/ggml-$name.bin", sizeMb, sha)

    private const val SHERPA_TTS = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models"

    /** A Hugging Face file pinned to a commit, so it cannot change unnoticed. */
    private fun hf(repo: String, commit: String, name: String, sizeMb: Long, sha: String, path: String = name): ModelFile =
        ModelFile(path, "https://huggingface.co/$repo/resolve/$commit/$name", sizeMb, sha)

/** Whisper (whisper.cpp GGML) — local transcription. */
    private val audio: List<ModelAsset> = listOf(
        ModelAsset(
            id = "whisper-large-v3-turbo", kind = "audio", engine = "whisper.cpp",
            label = "Whisper Large v3 Turbo (full) — 1.55 GB, SK/CZ",
            files = listOf(ggml("large-v3-turbo", 1550, "1fc70f774d38eb169993ac391eea357ef47c88757ef72ee5943879b7e8e2bc69")),
            note = "Full-precision turbo: the accuracy reference. Needs a phone with enough RAM.",
        ),
        ModelAsset(
            id = "whisper-large-v3-turbo-q8_0", kind = "audio", engine = "whisper.cpp",
            label = "Whisper Large v3 Turbo q8_0 — 874 MB, large q8",
            files = listOf(ggml("large-v3-turbo-q8_0", 874, "317eb69c11673c9de1e1f0d459b253999804ec71ac4c23c17ecf5fbe24e259a1")),
            note = "The q8 large option (large-v3 q8 is not published upstream); near-lossless.",
        ),
        ModelAsset(
            id = "whisper-small", kind = "audio", engine = "whisper.cpp",
            label = "Whisper Small (full) — 465 MB",
            files = listOf(ggml("small", 465, "1be3a9b2063867b937e64e2ec7483364a79917e157fa98c5d94b5c1fffea987b")),
            note = "Smaller full-precision reference; fast with lower accuracy.",
        ),
        ModelAsset(
            id = "whisper-medium-q8_0", kind = "audio", engine = "whisper.cpp",
            label = "Whisper Medium q8_0 — 823 MB",
            files = listOf(ggml("medium-q8_0", 823, "42a1ffcbe4167d224232443396968db4d02d4e8e87e213d3ee2e03095dea6502")),
            note = "Near-lossless medium; a good middle option.",
        ),
        ModelAsset(
            id = "whisper-small-q8_0", kind = "audio", engine = "whisper.cpp",
            label = "Whisper Small q8_0 — 264 MB",
            files = listOf(ggml("small-q8_0", 264, "49c8fb02b65e6049d5fa6c04f81f53b867b5ec9540406812c643f177317f779f")),
            note = "Near-lossless small; fits 4–6 GB phones.",
        ),
        ModelAsset(
            id = "whisper-base-q8_0", kind = "audio", engine = "whisper.cpp",
            label = "Whisper Base q8_0 — 81 MB",
            files = listOf(ggml("base-q8_0", 81, "c577b9a86e7e048a0b7eada054f4dd79a56bbfa911fbdacf900ac5b567cbb7d9")),
            note = "Low-memory option.",
        ),
        ModelAsset(
            id = "whisper-tiny-q8_0", kind = "audio", engine = "whisper.cpp",
            label = "Whisper Tiny q8_0 — 43 MB",
            files = listOf(ggml("tiny-q8_0", 43, "c2085835d3f50733e2ff6e4b41ae8a2b8d8110461e18821b09a15c40c42d1cca")),
            note = "Smallest usable option; low accuracy for Slovak.",
        ),
        ModelAsset(
            id = "parakeet-tdt-0.6b-v3", kind = "audio", engine = "sherpa-onnx-asr",
            label = "NVIDIA Parakeet TDT 0.6B v3 INT8 – 671 MB, 25 European languages",
            files = listOf(
                hf("csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8", "1b9656b62082e659d631466eedad15e7fa75b2e0", "encoder.int8.onnx",
                    653, "75746d7d8c3c386eb12e4a853f97bc821c577f2635aba078777ed3466c5dfd2f"),
                hf("csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8", "1b9656b62082e659d631466eedad15e7fa75b2e0", "decoder.int8.onnx",
                    12, "0222a86147299d4dee90edf95b6d13827edb42ad8b7c9cf0b2582f030937c0b5"),
                hf("csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8", "1b9656b62082e659d631466eedad15e7fa75b2e0", "joiner.int8.onnx",
                    6, "cbd02f3696e9944970111fb439d9c3fd365a80374565f13f2b9c7007d253fc98"),
                hf("csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8", "1b9656b62082e659d631466eedad15e7fa75b2e0", "tokens.txt",
                    1, "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"),
            ),
            note = "25 European languages including Slovak and Czech, with punctuation. Detects the language itself. CC-BY-4.0.",
        ),
        // Qwen3-ASR (Apache-2.0, ggml-org conversions) runs through the
        // bundled llama.cpp-omni mtmd audio projector. BF16 mmproj is the
        // documented quality reference; the text decoder is Q8_0 or BF16.
        ModelAsset(
            id = "qwen3-asr-0.6b-q8_0", kind = "audio", engine = "llama.cpp-omni",
            label = "Qwen3-ASR 0.6B Q8_0 + BF16 mmproj – 1.13 GB",
            files = listOf(
                ModelFile("Qwen3-ASR-0.6B-Q8_0.gguf",
                    "https://huggingface.co/ggml-org/Qwen3-ASR-0.6B-GGUF/resolve/main/Qwen3-ASR-0.6B-Q8_0.gguf", 768, "05c9e10cecb37f6fc0cac0e786195dba82f12c15021f0b8a09473dbf3b6f090d"),
                ModelFile("mmproj-Qwen3-ASR-0.6B-BF16.gguf",
                    "https://huggingface.co/ggml-org/Qwen3-ASR-0.6B-GGUF/resolve/main/mmproj-Qwen3-ASR-0.6B-BF16.gguf", 361, "64b9f36d7696ef6bab23c57350b96eaf076b0bfac10e1d431c160f5e0be66407"),
            ),
            note = "Smallest Qwen3-ASR, exact in English. It took Slovak for Polish in our test: use Parakeet or Whisper for Slovak.",
        ),
        ModelAsset(
            id = "qwen3-asr-0.6b", kind = "audio", engine = "llama.cpp-omni",
            label = "Qwen3-ASR 0.6B BF16 + BF16 mmproj – 1.80 GB",
            files = listOf(
                ModelFile("Qwen3-ASR-0.6B-BF16.gguf",
                    "https://huggingface.co/ggml-org/Qwen3-ASR-0.6B-GGUF/resolve/main/Qwen3-ASR-0.6B-BF16.gguf", 1439, "17bee7d9d2320b169f0ec5466567962df307640fbc5f122a41b4156cc7e290fe"),
                ModelFile("mmproj-Qwen3-ASR-0.6B-BF16.gguf",
                    "https://huggingface.co/ggml-org/Qwen3-ASR-0.6B-GGUF/resolve/main/mmproj-Qwen3-ASR-0.6B-BF16.gguf", 361, "64b9f36d7696ef6bab23c57350b96eaf076b0bfac10e1d431c160f5e0be66407"),
            ),
            note = "Full-precision 0.6B. Slovak is not among its languages and comes out as Czech or Polish: use Whisper.",
        ),
        ModelAsset(
            id = "qwen3-asr-1.7b-q8_0", kind = "audio", engine = "llama.cpp-omni",
            label = "Qwen3-ASR 1.7B Q8_0 + BF16 mmproj – 2.68 GB",
            files = listOf(
                ModelFile("Qwen3-ASR-1.7B-Q8_0.gguf",
                    "https://huggingface.co/ggml-org/Qwen3-ASR-1.7B-GGUF/resolve/main/Qwen3-ASR-1.7B-Q8_0.gguf", 2065, "cd5f5ce9d7c9c03ff47d54d7f2726e63a39e61e3001640c5d08b6e4d3aed1e6d"),
                ModelFile("mmproj-Qwen3-ASR-1.7B-BF16.gguf",
                    "https://huggingface.co/ggml-org/Qwen3-ASR-1.7B-GGUF/resolve/main/mmproj-Qwen3-ASR-1.7B-BF16.gguf", 612, "bcce9cc8214aa8b853e379df109f9c809d65857e2f20e26603d600a89f0e0ec2"),
            ),
            note = "Best accuracy per GB: 1.7B decoder at Q8_0 with the BF16 audio projector. Slovak is not among its languages and comes out as Czech or Polish: use Whisper.",
        ),
        ModelAsset(
            id = "qwen3-asr-1.7b", kind = "audio", engine = "llama.cpp-omni",
            label = "Qwen3-ASR 1.7B BF16 + BF16 mmproj – 4.49 GB",
            files = listOf(
                ModelFile("Qwen3-ASR-1.7B-BF16.gguf",
                    "https://huggingface.co/ggml-org/Qwen3-ASR-1.7B-GGUF/resolve/main/Qwen3-ASR-1.7B-BF16.gguf", 3881, "c6036bc325eb012b59695500cbd439f0128b6f8cc2b845bb23a4f02f836b0196"),
                ModelFile("mmproj-Qwen3-ASR-1.7B-BF16.gguf",
                    "https://huggingface.co/ggml-org/Qwen3-ASR-1.7B-GGUF/resolve/main/mmproj-Qwen3-ASR-1.7B-BF16.gguf", 612, "bcce9cc8214aa8b853e379df109f9c809d65857e2f20e26603d600a89f0e0ec2"),
            ),
            note = "The largest Qwen3-ASR: full BF16 1.7B decoder and projector. Needs a phone with 12 GB of memory. Slovak is not among its languages and comes out as Czech or Polish: use Whisper.",
        ),
    )

    /**
     * LCM-Dreamshaper v7 ONNX (full precision — the community INT8 quantisation
     * of the UNet produced garbage images, so it was removed from the catalog).
     * Verified on device: 4 steps generate a correct image.
     */
    private val image: List<ModelAsset> = listOf(
                ModelAsset(
            id = "lcm-sd15-onnx", kind = "image", engine = "onnxruntime",
            label = "LCM Dreamshaper v7 ONNX — 3.9 GB, 4 steps (full precision, verified)",
            files = listOf(
                ModelFile("unet/model.onnx",
                    "https://huggingface.co/SimianLuo/LCM_Dreamshaper_v7/resolve/main/unet/model.onnx", 2, "01c5869bc7cbf3fef1ec4a40415b1798860bb4bff4798bbef3c53e2f681471dd"),
                ModelFile("unet/model.onnx_data",
                    "https://huggingface.co/SimianLuo/LCM_Dreamshaper_v7/resolve/main/unet/model.onnx_data", 3279, "ef99ccc336de0e79f247fcb3d1398b3f3d1a02796916b88a351d7a83f570a31a"),
                ModelFile("text_encoder/model.onnx",
                    "https://huggingface.co/SimianLuo/LCM_Dreamshaper_v7/resolve/main/text_encoder/model.onnx", 470, "767d3fad6f9d5c0067f420f7227cb2b9816b6237216d35dcad006bcad9a1f65c"),
                ModelFile("vae_decoder/model.onnx",
                    "https://huggingface.co/SimianLuo/LCM_Dreamshaper_v7/resolve/main/vae_decoder/model.onnx", 189, "0ea3df9f76ff9de5cea29106f246bf9b71297d418b013404f91dae5a0ddba98e"),
                ModelFile("vae_encoder/model.onnx",
                    "https://huggingface.co/SimianLuo/LCM_Dreamshaper_v7/resolve/main/vae_encoder/model.onnx", 130, "f90150f8c77f4d7087939b1cbb74cc0fbcc2997b02559e750776cec0e210be52"),
                ModelFile("tokenizer/vocab.json",
                    "https://huggingface.co/SimianLuo/LCM_Dreamshaper_v7/resolve/main/tokenizer/vocab.json", 1),
                ModelFile("tokenizer/merges.txt",
                    "https://huggingface.co/SimianLuo/LCM_Dreamshaper_v7/resolve/main/tokenizer/merges.txt", 1),
            ),
            note = "LCM distilled SD 1.5, full-precision ONNX (by Tim Luo SimianLuo). Verified: generates a correct image in 4 steps.",
        ),
        ModelAsset(
            id = "dreamshaper-8-lcm-q8", kind = "image", engine = "sd.cpp",
            label = "DreamShaper 8 LCM Q8 – 1.8 GB, 4 to 8 steps",
            files = listOf(
                hf("haven-ai-companion/dreamshaper8-lcm-gguf", "56ac67e016b599c1eaf5be04e68980ff6bbdfa32", "DreamShaper8_LCM_q8_0.gguf",
                    1802, "dd06826d1eca711efa38190395a5ee949d0427fc6422c39433358a815e5b066c"),
            ),
            note = "One of the most popular Stable Diffusion 1.5 models, in its fast version. CreativeML OpenRAIL-M.",
            runtimeAvailable = true,
        ),
        ModelAsset(
            id = "sd-turbo-q8", kind = "image", engine = "sd.cpp",
            label = "SD-Turbo Q8 – 2.0 GB, 1 to 4 steps",
            files = listOf(
                hf("Green-Sky/SD-Turbo-GGUF", "19a31586d02d64a73b4419bc193b3ecfaf38e1f0", "sd_turbo-f16-q8_0.gguf",
                    2024, "d50be7655f0a554cf8041c145d88b210bd5f3c545423119dee62ae08cae51580"),
            ),
            note = "The fastest option: one to four steps. Stability AI licence, check it before commercial use.",
            runtimeAvailable = true,
        ),
        ModelAsset(
            id = "stable-diffusion-v1-5-q8", kind = "image", engine = "sd.cpp",
            label = "Stable Diffusion 1.5 Q8 – 1.8 GB, 15 or more steps",
            files = listOf(
                hf("second-state/stable-diffusion-v1-5-GGUF", "031b5f5df991f511b3f5fa8fed6d99048ababb69", "stable-diffusion-v1-5-pruned-emaonly-Q8_0.gguf",
                    1764, "d0555243938c62faeefb4ac93f6c7a053ad373a4290c5256bce229aeb193bf94"),
            ),
            note = "The classic base model. Needs at least 15 steps, so one picture takes several minutes. CreativeML OpenRAIL-M.",
            runtimeAvailable = true,
        ),
        // Z-Image Turbo (Tongyi-MAI) GGUF — runtime pending: stable-diffusion.cpp
        // also needs the Qwen3-4B text encoder and the FLUX VAE, which are not wired yet.
        // Real files from unsloth/Z-Image-Turbo-GGUF. Very large: expect long load and high RAM use.
        ModelAsset(
            id = "z-image-turbo-q2-k", kind = "image", engine = "sd.cpp", runtimeAvailable = false,
            label = "Z-Image Turbo Q2_K — 2.3 GB, generative image / refine (sd.cpp)",
            files = listOf(
                ModelFile("z-image-turbo-Q2_K.gguf",
                    "https://huggingface.co/unsloth/Z-Image-Turbo-GGUF/resolve/b40f712c569ecfff42f2307dcc43399ae1d71318/z-image-turbo-Q2_K.gguf", 2205, "84e9fc7512a783b07b86fa7f096ed0a27d33b1649e3da352bf5303775e6571b3"),
            ),
            note = Z_IMAGE_NOTE,
        ),
        ModelAsset(
            id = "z-image-turbo-q4-k-m", kind = "image", engine = "sd.cpp", runtimeAvailable = false,
            label = "Z-Image Turbo Q4_K_M — 3.7 GB, better quality (sd.cpp)",
            files = listOf(
                ModelFile("z-image-turbo-Q4_K_M.gguf",
                    "https://huggingface.co/unsloth/Z-Image-Turbo-GGUF/resolve/b40f712c569ecfff42f2307dcc43399ae1d71318/z-image-turbo-Q4_K_M.gguf", 3672, "4ab6bceb1f0b82c9e725f123848018eac662a6fc1d467c019e13e701afb7b55c"),
            ),
            note = Z_IMAGE_NOTE,
        ),
        ModelAsset(
            id = "z-image-turbo-q8-0", kind = "image", engine = "sd.cpp", runtimeAvailable = false,
            label = "Z-Image Turbo Q8_0 — 6.9 GB, near-lossless (sd.cpp)",
            files = listOf(
                ModelFile("z-image-turbo-Q8_0.gguf",
                    "https://huggingface.co/unsloth/Z-Image-Turbo-GGUF/resolve/b40f712c569ecfff42f2307dcc43399ae1d71318/z-image-turbo-Q8_0.gguf", 6890, "f163d60b0eb427469510b8226243d196574a18139a2e40c017409cfbda95ecfe"),
            ),
            note = Z_IMAGE_NOTE,
        ),
            )

    private val upscale: List<ModelAsset> = listOf(
        ModelAsset(
            id = "realesrgan-x4plus-ncnn", kind = "upscale", engine = "vulkan-ncnn",
            label = "Real-ESRGAN x4plus NCNN — 45 MB, general photos",
            files = listOf(
                ModelFile("realesrgan-x4plus-ncnn.zip",
                    "https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/realesrgan-ncnn-vulkan-20220424-ubuntu.zip", 45, "e5aa6eb131234b87c0c51f82b89390f5e3e642b7b70f2b9bbe95b6a285a40c96"),
            ),
            note = "Best all-rounder for photos, scans, screenshots. Zip auto-extracted.",
        ),
        ModelAsset(
            id = "realesrgan-x4plus-anime-6b", kind = "upscale", engine = "vulkan-ncnn",
            label = "Real-ESRGAN x4plus Anime (NCNN) — 45 MB, illustration/anime",
            files = listOf(
                ModelFile("realesrgan-x4plus-anime-6b.zip",
                    "https://github.com/xinntao/Real-ESRGAN/releases/download/v0.2.5.0/realesrgan-ncnn-vulkan-20220424-ubuntu.zip", 45, "e5aa6eb131234b87c0c51f82b89390f5e3e642b7b70f2b9bbe95b6a285a40c96"),
            ),
            note = "Same official zip; pickWeights prefers the anime .param/.bin pair.",
        ),
        // ---------- Upscayl ncnn models (raw files from the official upscayl repo) ----------
        ModelAsset(
            id = "upscayl-standard-4x", kind = "upscale", engine = "vulkan-ncnn",
            label = "Upscayl Standard 4x — 32 MB, general photos",
            files = listOf(
                ModelFile("upscayl-standard-4x.param",
                    "https://raw.githubusercontent.com/upscayl/upscayl/e1aeaf1217b6061b4212b87c9fd421984f73e437/resources/models/upscayl-standard-4x.param", 1, "35330ececcea33b6c397a72548e788d5d53becee4734c50b7fada36e89f10a86"),
                ModelFile("upscayl-standard-4x.bin",
                    "https://raw.githubusercontent.com/upscayl/upscayl/e1aeaf1217b6061b4212b87c9fd421984f73e437/resources/models/upscayl-standard-4x.bin", 32),
            ),
            note = "Upscayl's standard 4x Real-ESRGAN model. Good default for photos and screenshots.",
        ),
        ModelAsset(
            id = "upscayl-lite-4x", kind = "upscale", engine = "vulkan-ncnn",
            label = "Upscayl Lite 4x — 3 MB, fastest / low RAM",
            files = listOf(
                ModelFile("upscayl-lite-4x.param",
                    "https://raw.githubusercontent.com/upscayl/upscayl/e1aeaf1217b6061b4212b87c9fd421984f73e437/resources/models/upscayl-lite-4x.param", 1, "22174924330297357434ad21ed0af7f4b820008d2a502b492754d130d4142714"),
                ModelFile("upscayl-lite-4x.bin",
                    "https://raw.githubusercontent.com/upscayl/upscayl/e1aeaf1217b6061b4212b87c9fd421984f73e437/resources/models/upscayl-lite-4x.bin", 3),
            ),
            note = "Ultra-light Upscayl 4x model: lowest memory and fastest; good for weak phones.",
        ),
        ModelAsset(
            id = "upscayl-high-fidelity-4x", kind = "upscale", engine = "vulkan-ncnn",
            label = "Upscayl High Fidelity 4x — 32 MB, realistic detail",
            files = listOf(
                ModelFile("high-fidelity-4x.param",
                    "https://raw.githubusercontent.com/upscayl/upscayl/e1aeaf1217b6061b4212b87c9fd421984f73e437/resources/models/high-fidelity-4x.param", 1, "4576ed5c2fc5fa250d3c3d585ef02248f26abdfc1867088078f501fe71e5d61e"),
                ModelFile("high-fidelity-4x.bin",
                    "https://raw.githubusercontent.com/upscayl/upscayl/e1aeaf1217b6061b4212b87c9fd421984f73e437/resources/models/high-fidelity-4x.bin", 32),
            ),
            note = "Upscayl High Fidelity — keeps natural texture, avoids over-sharpening.",
        ),
        ModelAsset(
            id = "upscayl-remacri-4x", kind = "upscale", engine = "vulkan-ncnn",
            label = "Upscayl Remacri 4x — 32 MB, faces / illustrations",
            files = listOf(
                ModelFile("remacri-4x.param",
                    "https://raw.githubusercontent.com/upscayl/upscayl/e1aeaf1217b6061b4212b87c9fd421984f73e437/resources/models/remacri-4x.param", 1, "859ecba5b3592ecf3e76c93bed65e9f627b5236dd696aae5a84ecf8c93ab65ce"),
                ModelFile("remacri-4x.bin",
                    "https://raw.githubusercontent.com/upscayl/upscayl/e1aeaf1217b6061b4212b87c9fd421984f73e437/resources/models/remacri-4x.bin", 32),
            ),
            note = "Upscayl Remacri — optimized for faces, anime and illustrations.",
        ),
        ModelAsset(
            id = "upscayl-ultramix-balanced-4x", kind = "upscale", engine = "vulkan-ncnn",
            label = "Upscayl Ultramix Balanced 4x — 32 MB, all-rounder",
            files = listOf(
                ModelFile("ultramix-balanced-4x.param",
                    "https://raw.githubusercontent.com/upscayl/upscayl/e1aeaf1217b6061b4212b87c9fd421984f73e437/resources/models/ultramix-balanced-4x.param", 1, "859ecba5b3592ecf3e76c93bed65e9f627b5236dd696aae5a84ecf8c93ab65ce"),
                ModelFile("ultramix-balanced-4x.bin",
                    "https://raw.githubusercontent.com/upscayl/upscayl/e1aeaf1217b6061b4212b87c9fd421984f73e437/resources/models/ultramix-balanced-4x.bin", 32),
            ),
            note = "Upscayl Ultramix Balanced — good all-rounder for mixed content.",
        ),
        ModelAsset(
            id = "upscayl-ultrasharp-4x", kind = "upscale", engine = "vulkan-ncnn",
            label = "Upscayl Ultrasharp 4x — 32 MB, maximum sharpness",
            files = listOf(
                ModelFile("ultrasharp-4x.param",
                    "https://raw.githubusercontent.com/upscayl/upscayl/e1aeaf1217b6061b4212b87c9fd421984f73e437/resources/models/ultrasharp-4x.param", 1, "0136ca83686809a8f17f7111f11b951e8db93610e24b7f4137c9ffe4dbc4a806"),
                ModelFile("ultrasharp-4x.bin",
                    "https://raw.githubusercontent.com/upscayl/upscayl/e1aeaf1217b6061b4212b87c9fd421984f73e437/resources/models/ultrasharp-4x.bin", 32),
            ),
            note = "Upscayl Ultrasharp — maximum detail and sharpness; can add slight artifacts on soft images.",
        ),
        ModelAsset(
            id = "upscayl-digital-art-4x", kind = "upscale", engine = "vulkan-ncnn",
            label = "Upscayl Digital Art 4x — 9 MB, drawings / manga",
            files = listOf(
                ModelFile("digital-art-4x.param",
                    "https://raw.githubusercontent.com/upscayl/upscayl/e1aeaf1217b6061b4212b87c9fd421984f73e437/resources/models/digital-art-4x.param", 1, "2b8fb6e0ae4d2d85704ca08c119a2f5ea40add4f2ecd512eb7f4cd44b6127ed4"),
                ModelFile("digital-art-4x.bin",
                    "https://raw.githubusercontent.com/upscayl/upscayl/e1aeaf1217b6061b4212b87c9fd421984f73e437/resources/models/digital-art-4x.bin", 9),
            ),
            note = "Upscayl Digital Art — designed for drawings, manga and flat-color illustrations.",
        ),
    )

/**
 * MiniCPM-V 4.7 35B-A3B through OpenBMB's `llama.cpp-omni` (LES).
 *
 * This is an optional 16.6 GB download and needs a fast phone with ~12 GB RAM.
 * The LCO repack is expert-major and cannot be read by standard llama.cpp; the
 * bundled `libllamomni.so` is the only runtime that understands it.
 */
private val les: List<ModelAsset> = listOf(
    ModelAsset(
        id = "minicpm-v47-1b",
        kind = "les",
        engine = "llama.cpp-omni",
        label = "MiniCPM-V 4.7 1B Q4_K_M + mmproj — 1.8 GB (LES engine, ≥4 GB RAM)",
        files = listOf(
            ModelFile(
                "MiniCPM-V-4_7-1B-Q4_K_M.gguf",
                "https://huggingface.co/openbmb/MiniCPM-V-4.7-1B-gguf/resolve/main/MiniCPM-V-4_7-1B-Q4_K_M.gguf",
                672,
                "f18f594747e5317ab490cff9c06339c9cfb89acbe2f02ebc48a4e167bc23576d",
            ),
            ModelFile(
                "mmproj-model-f16.gguf",
                "https://huggingface.co/openbmb/MiniCPM-V-4.7-1B-gguf/resolve/main/mmproj-model-f16.gguf",
                1_110,
                "fb9cc047a3cdad5317fd8433a4aeda2d22f00f02ca4bd93b34ad84165b25a900",
            ),
        ),
        note = "Dense 1B MiniCPM-V 4.7 for phones with 4–8 GB RAM. Same " +
            "llama.cpp-omni engine; a practical fallback when the 35B model is too large.",
        runtimeAvailable = true,
    ),
    ModelAsset(
        id = "minicpm-v47-35b-les",
        kind = "les",
        engine = "llama.cpp-omni",
        label = "MiniCPM-V 4.7 35B-A3B LCO Q3_gud — 16.6 GB (LES, ≥12 GB RAM)",
        files = listOf(
            ModelFile(
                "LCO-MiniCPM-V-4_7-35B-A3B-mix_q3gud_im.gguf",
                "https://huggingface.co/LComni/LCO-MiniCPM-V-4.7-35B-A3B-gguf/resolve/main/LCO-MiniCPM-V-4_7-35B-A3B-mix_q3gud_im.gguf",
                15_504, // MB; 15,504,371,712 bytes
                "9ad86afa0e2191127ae527548c125b01960b1f10ef10b4de14352da3872a58ba",
            ),
            ModelFile(
                "mmproj-model-f16.gguf",
                "https://huggingface.co/LComni/LCO-MiniCPM-V-4.7-35B-A3B-gguf/resolve/main/mmproj-model-f16.gguf",
                1_120, // MB; 1,119,575,840 bytes
                "bff3b688e14c300eca273092c37c50a0ddfcc2054e079af1a0480edeed5d20f1",
            ),
        ),
        note = "First 35B-class MoE designed for phones: 40 layers, 256 experts, " +
            "8 active. Streams experts from flash with LES; needs fast storage and " +
            "about 12 GB RAM. Optional experiment, not needed for normal use.",
        runtimeAvailable = true,
    ),

    // General GGUF LLM/VLM models, run by the same bundled llama.cpp-omni.
    // The engine binary is present, but these architectures have not been run
    // on this phone yet, so the UI marks them experimental.
    ModelAsset(
        id = "deepseek-v4-pro-4b-heretic",
        kind = "les",
        engine = "llama.cpp-omni",
        label = "DeepSeek-V4-Pro dist. Qwen3.5 4B heretic Q4_K_M + mmproj - 3.2 GB",
        files = listOf(
            ModelFile(
                "DeepSeek-V4-Pro-Qwen3.5-4B-UNCENSORED-heretic.Q4_K_M.gguf",
                "https://huggingface.co/mradermacher/DeepSeek-V4-Pro-Qwen3.5-4B-UNCENSORED-heretic-GGUF/resolve/main/DeepSeek-V4-Pro-Qwen3.5-4B-UNCENSORED-heretic.Q4_K_M.gguf",
                2_783,
            ),
            ModelFile(
                "DeepSeek-V4-Pro-Qwen3.5-4B-UNCENSORED-heretic.mmproj-Q8_0.gguf",
                "https://huggingface.co/mradermacher/DeepSeek-V4-Pro-Qwen3.5-4B-UNCENSORED-heretic-GGUF/resolve/main/DeepSeek-V4-Pro-Qwen3.5-4B-UNCENSORED-heretic.mmproj-Q8_0.gguf",
                367,
            ),
        ),
        note = "runtime_pending: the Qwen3.5-VL architecture is not yet verified " +
            "with the bundled llama.cpp-omni; needs ~6 GB RAM. Apache-2.0 weights.",
        runtimeAvailable = false,
    ),
    ModelAsset(
        id = "deepseek-v4-pro-9b-heretic",
        kind = "les",
        engine = "llama.cpp-omni",
        label = "DeepSeek-V4-Pro dist. Qwen3.5 9B heretic Q4_K_M + mmproj - 6.4 GB",
        files = listOf(
            ModelFile(
                "DeepSeek-V4-Pro-Qwen3.5-9B-UNCENSORED-heretic.Q4_K_M.gguf",
                "https://huggingface.co/mradermacher/DeepSeek-V4-Pro-Qwen3.5-9B-UNCENSORED-heretic-GGUF/resolve/main/DeepSeek-V4-Pro-Qwen3.5-9B-UNCENSORED-heretic.Q4_K_M.gguf",
                5_780,
            ),
            ModelFile(
                "DeepSeek-V4-Pro-Qwen3.5-9B-UNCENSORED-heretic.mmproj-Q8_0.gguf",
                "https://huggingface.co/mradermacher/DeepSeek-V4-Pro-Qwen3.5-9B-UNCENSORED-heretic-GGUF/resolve/main/DeepSeek-V4-Pro-Qwen3.5-9B-UNCENSORED-heretic.mmproj-Q8_0.gguf",
                624,
            ),
        ),
        note = "Validated on the V2415 on 2026-12-10: text generation works with " +
            "the resident lwllama engine (Qwen3.5 9B, Q4_K_M). The mmproj vision " +
            "projector is not wired into the JNI engine yet. Apache-2.0 weights.",
        runtimeAvailable = true,
    ),
    ModelAsset(
        id = "nemotron-3.5-bolt-e4b",
        kind = "les",
        engine = "llama.cpp-omni",
        label = "NVIDIA Nemotron 3.5 Bolt E4B Q4_K_XL + mmproj - 5.6 GB",
        files = listOf(
            ModelFile(
                "NVIDIA-Nemotron-3.5-Bolt-E4B-UD-Q4_K_XL.gguf",
                "https://huggingface.co/unsloth/NVIDIA-Nemotron-3.5-Bolt-E4B-GGUF/resolve/main/NVIDIA-Nemotron-3.5-Bolt-E4B-UD-Q4_K_XL.gguf",
                5_060,
            ),
            ModelFile(
                "mmproj-Q8_0.gguf",
                "https://huggingface.co/unsloth/NVIDIA-Nemotron-3.5-Bolt-E4B-GGUF/resolve/main/mmproj-Q8_0.gguf",
                560,
            ),
        ),
        note = "runtime_pending: NVIDIA Open Model License (see the model card); " +
            "the architecture is unverified on this phone.",
        runtimeAvailable = false,
    ),
    ModelAsset(
        id = "qwythos-9b-mythos",
        kind = "les",
        engine = "llama.cpp-omni",
        label = "Qwythos 9B Claude-Mythos 5 Q4_K_M + mmproj - 6.5 GB",
        files = listOf(
            ModelFile(
                "Qwythos-9B-Claude-Mythos-5-1M-Q4_K_M.gguf",
                "https://huggingface.co/empero-ai/Qwythos-9B-Claude-Mythos-5-1M-GGUF/resolve/main/Qwythos-9B-Claude-Mythos-5-1M-Q4_K_M.gguf",
                5_629,
            ),
            ModelFile(
                "mmproj-Qwythos-9B-Claude-Mythos-5-1M-F16.gguf",
                "https://huggingface.co/empero-ai/Qwythos-9B-Claude-Mythos-5-1M-GGUF/resolve/main/mmproj-Qwythos-9B-Claude-Mythos-5-1M-F16.gguf",
                918,
            ),
        ),
        note = "runtime_pending: 9B vision-language model; architecture unverified " +
            "with llama.cpp-omni. Apache-2.0 weights.",
        runtimeAvailable = false,
    ),
)

/** VLM: runtime is llama.cpp (libmtmd) — not bundled yet; experimental. */
    private val vlm: List<ModelAsset> = listOf(
        ModelAsset(
            id = "qwen3.5-0.8b", kind = "vlm", engine = "llama.cpp",
            label = "Qwen3.5 0.8B Q8 – 1.0 GB, chat and pictures",
            files = listOf(
                hf("unsloth/Qwen3.5-0.8B-GGUF", "6ab461498e2023f6e3c1baea90a8f0fe38ab64d0", "Qwen3.5-0.8B-Q8_0.gguf",
                    812, "0ad885ffd4bb022fc4f0d33a3308fa108ef8613159d3b3a67e23abca056b7a6c"),
                hf("unsloth/Qwen3.5-0.8B-GGUF", "6ab461498e2023f6e3c1baea90a8f0fe38ab64d0", "mmproj-F16.gguf",
                    205, "56e4c6cfe73b0c82e3e82bc518d7591997e61d81f723fc41a586f4fa69ea2453"),
            ),
            note = "Small and quick; answers questions and describes pictures. Apache-2.0.",
            runtimeAvailable = true,
        ),
        ModelAsset(
            id = "qwen3.5-2b", kind = "vlm", engine = "llama.cpp",
            label = "Qwen3.5 2B Q4 – 1.9 GB, chat and pictures",
            files = listOf(
                hf("unsloth/Qwen3.5-2B-GGUF", "f6d5376be1edb4d416d56da11e5397a961aca8ae", "Qwen3.5-2B-Q4_K_M.gguf",
                    1281, "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223"),
                hf("unsloth/Qwen3.5-2B-GGUF", "f6d5376be1edb4d416d56da11e5397a961aca8ae", "mmproj-F16.gguf",
                    668, "7035e9cb8d7c6a9681d07eef9a364783e86ea4cd73faab2eabb4f43a101830c7"),
            ),
            note = "A good balance of speed and quality for most phones. Apache-2.0.",
            runtimeAvailable = true,
        ),
        ModelAsset(
            id = "qwen3.5-4b", kind = "vlm", engine = "llama.cpp",
            label = "Qwen3.5 4B Q4 – 3.4 GB, chat and pictures",
            files = listOf(
                hf("unsloth/Qwen3.5-4B-GGUF", "e87f176479d0855a907a41277aca2f8ee7a09523", "Qwen3.5-4B-Q4_K_M.gguf",
                    2741, "00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4"),
                hf("unsloth/Qwen3.5-4B-GGUF", "e87f176479d0855a907a41277aca2f8ee7a09523", "mmproj-F16.gguf",
                    672, "cd88edcf8d031894960bb0c9c5b9b7e1fea6ebee02b9f7ce925a00d12891f864"),
            ),
            note = "Better answers; for phones with 8 GB of memory or more. Apache-2.0.",
            runtimeAvailable = true,
        ),
        ModelAsset(
            id = "qwen3-vl-2b", kind = "vlm", engine = "llama.cpp",
            label = "Qwen3-VL 2B Q4 – 1.6 GB, pictures",
            files = listOf(
                hf("Qwen/Qwen3-VL-2B-Instruct-GGUF", "52d6c8ffea26cc873ac5ad116f8631268d7eb503", "Qwen3VL-2B-Instruct-Q4_K_M.gguf",
                    1107, "089d75c52f4b7ffc56ba998ffc50aae89fcafc755f9e7208aacca281dca6c2ae"),
                hf("Qwen/Qwen3-VL-2B-Instruct-GGUF", "52d6c8ffea26cc873ac5ad116f8631268d7eb503", "mmproj-Qwen3VL-2B-Instruct-Q8_0.gguf",
                    445, "f9a68fabba69c3b81e153367b2c7521030b0fa8bb0de400c9599c8e6725f9c82"),
            ),
            note = "Made for pictures, documents and text in photos. Apache-2.0.",
            runtimeAvailable = true,
        ),
        ModelAsset(
            id = "minicpm-v-4.6", kind = "vlm", engine = "llama.cpp",
            label = "MiniCPM-V 4.6 Q4 – 1.6 GB, pictures",
            files = listOf(
                hf("openbmb/MiniCPM-V-4.6-gguf", "ac0c3e0252360919973176bf63a2dbffdc67d6bd", "MiniCPM-V-4_6-Q4_K_M.gguf",
                    529, "6b0c74962c44bc6bf4b655b9b02c13eda9d5a0491543ae976d1ac18e4b7892e2"),
                hf("openbmb/MiniCPM-V-4.6-gguf", "ac0c3e0252360919973176bf63a2dbffdc67d6bd", "mmproj-model-f16.gguf",
                    1109, "ca931d861d0801d9003e50697cd764721a334107c0e0415a51168ee1938462de"),
            ),
            note = "A small model for describing pictures. Apache-2.0.",
            runtimeAvailable = true,
        ),
        ModelAsset(
            id = "gemma-4-e2b-vision", kind = "vlm", engine = "llama.cpp",
            label = "Gemma 4 E2B Q4 – 4.1 GB, chat and pictures",
            files = listOf(
                hf("unsloth/gemma-4-E2B-it-GGUF", "0314792d7f1f7e229411f620751375812bb9faf2", "gemma-4-E2B-it-Q4_K_M.gguf",
                    3107, "740185b21d22ceb83a11c3aa62ad5842ef32c70f6096d756bbee85a1e4ec34b8"),
                hf("unsloth/gemma-4-E2B-it-GGUF", "0314792d7f1f7e229411f620751375812bb9faf2", "mmproj-F16.gguf",
                    986, "140be8d7849741f88c50757d529b84373ee8e27052cc2236855b537f4a8215fa"),
            ),
            note = "Google's phone-sized model with picture input; needs 8 GB of memory or more. Apache-2.0.",
            runtimeAvailable = true,
        ),
        ModelAsset(
            id = "gemma4-e2b-gguf", kind = "vlm", engine = "llama.cpp",
            label = "Gemma4 E2B Instruct Q4_0 (text) - 3.2 GB",
            files = listOf(
                ModelFile("gemma-4-E2B_q4_0-it.gguf",
                    "https://huggingface.co/google/gemma-4-E2B-it-qat-q4_0-gguf/resolve/main/gemma-4-E2B_q4_0-it.gguf", 3194, "fa401b55b07ee70a54c6dae3903c783a6e65064312529ea57175cb5f8dec6634"),
            ),
            note = "Gemma4 E2B for text post-processing (cleanup, translate, rewrite). Text-only, no vision.",
            runtimeAvailable = false,
        ),
        // smolvlm-500m-gguf removed: superseded by smolvlm2-500m-gguf (newer, video-capable).
        ModelAsset(
            id = "smolvlm2-500m-gguf", kind = "vlm", engine = "llama.cpp",
            label = "SmolVLM2 500M Video Instruct Q8_0 + mmproj — 520 MB",
            files = listOf(
                ModelFile("SmolVLM2-500M-Video-Instruct-Q8_0.gguf",
                    "https://huggingface.co/ggml-org/SmolVLM2-500M-Video-Instruct-GGUF/resolve/main/SmolVLM2-500M-Video-Instruct-Q8_0.gguf", 417, "6f67b8036b2469fcd71728702720c6b51aebd759b78137a8120733b4d66438bc"),
                ModelFile("mmproj-SmolVLM2-500M-Video-Instruct-Q8_0.gguf",
                    "https://huggingface.co/ggml-org/SmolVLM2-500M-Video-Instruct-GGUF/resolve/main/mmproj-SmolVLM2-500M-Video-Instruct-Q8_0.gguf", 104, "921dc7e259f308e5b027111fa185efcbf33db13f6e35749ddf7f5cdb60ef520b"),
            ),
            note = "On-device caption/chat uses the bundled llama.cpp VLM runtime (libsmolvlm_jni); CPU only.",
            runtimeAvailable = true,
        ),
        ModelAsset(
            id = "smolvlm2-2.2b-gguf", kind = "vlm", engine = "llama.cpp",
            label = "SmolVLM2 2.2B Instruct Q4_K_M + mmproj Q8_0 — 1.7 GB",
            files = listOf(
                ModelFile("SmolVLM2-2.2B-Instruct-Q4_K_M.gguf",
                    "https://huggingface.co/ggml-org/SmolVLM2-2.2B-Instruct-GGUF/resolve/main/SmolVLM2-2.2B-Instruct-Q4_K_M.gguf", 1112, "0cf76814555b8665149075b74ab6b5c1d428ea1d3d01c1918c12012e8d7c9f58"),
                ModelFile("mmproj-SmolVLM2-2.2B-Instruct-Q8_0.gguf",
                    "https://huggingface.co/ggml-org/SmolVLM2-2.2B-Instruct-GGUF/resolve/main/mmproj-SmolVLM2-2.2B-Instruct-Q8_0.gguf", 592, "ae07ea1facd07dd3230c4483b63e8cda96c6944ad2481f33d531f79e892dd024"),
            ),
            note = "Larger SmolVLM2 for better captions/chat. Needs 8 GB+ free RAM; the same bundled llama.cpp runtime, not load-validated on the V2415.",
            runtimeAvailable = true,
        ),
        ModelAsset(
            id = "liquid-fusion-vl-2b", kind = "vlm", engine = "llama.cpp",
            label = "Liquid Fusion VL 2B Q4_K_M + mmproj — 1.41 GB (runtime pending)",
            files = listOf(
                ModelFile("Liquid-Fusion-VL-2B-Q4_K_M.gguf",
                    "https://huggingface.co/adriandj3/Liquid-Fusion-VL-2B/resolve/main/Liquid-Fusion-VL-2B-Q4_K_M.gguf", 1049, "1e6ff29fd5e3748de091724ec6ff6ede22102668c10ce7cf45eefe014c44d670"),
                ModelFile("mmproj-Liquid-Fusion-VL-2B-F16.gguf",
                    "https://huggingface.co/adriandj3/Liquid-Fusion-VL-2B/resolve/main/mmproj-Liquid-Fusion-VL-2B-F16.gguf", 361, "af1c740ea59f8bb935a18f6113dada82485dbc6e20b1f8839276ee9538f9eb6d"),
            ),
            note = "runtime_pending: llama.cpp LFM3-VL support is still upstream review. LFM Open License v1.0 with commercial threshold. Benchmarks are self-reported.",
            runtimeAvailable = false,
        ),
                        // moondream2-text-v1 removed: URL 404 + redundant (smolvlm2 covers captioning).
    )

/** OCR: Xiaomi-OCR-0 as the official LiteRT-LM conversion (com.google.ai.edge.litertlm). */
private val ocr: List<ModelAsset> = listOf(
        ModelAsset(
            id = "pp-ocrv6-small", kind = "ocr", engine = "onnxruntime",
            label = "PP-OCRv6 small – 31 MB, about 50 languages",
            files = listOf(
                hf("PaddlePaddle/PP-OCRv6_small_det_onnx", "28fe5895c24fd108c19eb3e8479f4ab385fbfc62", "inference.onnx",
                    10, "d73e0058b7a8086bbd57f3d10b8bcd4ff95363f67e06e2762b5e814fe9c9410e", "det.onnx"),
                hf("PaddlePaddle/PP-OCRv6_small_rec_onnx", "b8f84f0b80c529de40b4fbb3544b84fa7233a513", "inference.onnx",
                    21, "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634", "rec.onnx"),
                hf("PaddlePaddle/PP-OCRv6_small_rec_onnx", "b8f84f0b80c529de40b4fbb3544b84fa7233a513", "inference.yml",
                    1, "ab078671bb49f06228eadccd34f1bb501e157f7a047095ffb943ba81512c77d1"),
            ),
            note = "The newest PaddleOCR: one model for Latin scripts (Slovak, Czech, …), English, Chinese and Japanese. Apache-2.0.",
        ),
        ModelAsset(
            id = "pp-ocrv6-medium", kind = "ocr", engine = "onnxruntime",
            label = "PP-OCRv6 medium – 139 MB, about 50 languages",
            files = listOf(
                hf("PaddlePaddle/PP-OCRv6_medium_det_onnx", "61323801669c338b7891481ec7bac61ce31b576a", "inference.onnx",
                    62, "eb13b44b25bb36f89528b68720af8a61d9cf381176107f465db1757b65d086e1", "det.onnx"),
                hf("PaddlePaddle/PP-OCRv6_medium_rec_onnx", "50c7eacafc52fa7bcf4194e8cd08e46f8558504b", "inference.onnx",
                    77, "9c09abf0957f7968c7586464b7397b84ad2387a0497a351af40e9acc71b673ba", "rec.onnx"),
                hf("PaddlePaddle/PP-OCRv6_medium_rec_onnx", "50c7eacafc52fa7bcf4194e8cd08e46f8558504b", "inference.yml",
                    1, "991b700facf5b50a7de193468207d5f4255b538dde0d312ae3b7c7a9b6873129"),
            ),
            note = "The most accurate PaddleOCR model for the phone; slower. Apache-2.0.",
        ),
        ModelAsset(
            id = "pp-ocrv6-tiny", kind = "ocr", engine = "onnxruntime",
            label = "PP-OCRv6 tiny – 6 MB",
            files = listOf(
                hf("PaddlePaddle/PP-OCRv6_tiny_det_onnx", "2ba1506c0380b8f0b03dd142459aac66d4421f6c", "inference.onnx",
                    2, "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8", "det.onnx"),
                hf("PaddlePaddle/PP-OCRv6_tiny_rec_onnx", "2612ab37152ae0a677521bae4e1e3d4fb4cf7c30", "inference.onnx",
                    4, "9ef676d6ed3c88256a2d92c640c44f25b0c40947e111b14b8be8f594091563e6", "rec.onnx"),
                hf("PaddlePaddle/PP-OCRv6_tiny_rec_onnx", "2612ab37152ae0a677521bae4e1e3d4fb4cf7c30", "inference.yml",
                    1, "66170210bad538e83fff3c4a3867e547d6bf20b50d64b20347c4b913f3034ea1"),
            ),
            note = "The smallest and fastest one, with more mistakes. Apache-2.0.",
        ),
    ModelAsset(
        id = "xiaomi-ocr-0", kind = "ocr", engine = "litertlm",
        label = "Xiaomi-OCR-0 int8 LiteRT-LM — 1.25 GB, OCR / tables / key info",
        files = listOf(
            ModelFile("Xiaomi-OCR-0_int8.litertlm",
                "https://huggingface.co/litert-community/Xiaomi-OCR-0/resolve/main/Xiaomi-OCR-0_int8.litertlm",
                1254, "abefa73d81b2dcb880db6909ccf04413867f14b8b4e3abd368b9340442564e5d"),
        ),
        note = "Official Google conversion (litert-community, min runtime 0.19.0). " +
               "Runs on CPU: ~10-60 s per page, peak RAM ~3-4 GB — the server " +
               "refuses OCR with an honest 503 when memory is short.",
    ),
    // ---------- Baidu PaddleOCR PP-OCRv5 (ONNX: det + rec + dictionary) ----------
    // Real files: det from webnn/PP-OCRv5-ONNX, recognition from PaddlePaddle
    // *_PP-OCRv5_mobile_rec_onnx, keys from qefro/pp-OCRv5-6-ncnn. Runs through
    // the bundled onnxruntime (PpOcrOnnxEngine), so no extra native library is needed.
    ModelAsset(
        id = "pp-ocrv5-latin", kind = "ocr", engine = "onnxruntime",
        label = "Baidu PaddleOCR PP-OCRv5 Latin — 14 MB, Slovak/Czech/English",
        files = listOf(
            ModelFile("det.onnx",
                "https://huggingface.co/webnn/PP-OCRv5-ONNX/resolve/006b4419a415072fbb16a1d7d0d8548f789a8fae/ch_PP-OCRv5_det.onnx", 5, "d7fe3ea74652890722c0f4d02458b7261d9f5ae6c92904d05707c9eb155c7924"),
            ModelFile("rec.onnx",
                "https://huggingface.co/PaddlePaddle/latin_PP-OCRv5_mobile_rec_onnx/resolve/89d3a50e2c27e2e7cceeab0e944c25c807d5db4f/inference.onnx", 8, "7888113072263cb471b93f66dd5e2ad70548dc526fa1ace760d0d973dd121498"),
            ModelFile("dict.txt",
                "https://huggingface.co/qefro/pp-OCRv5-6-ncnn/resolve/aa770c1e01b22010522bfaebe3f9bc4d239984fc/ppocr_keys_latin.txt", 1, "c7677f6a3e7ed4ba3f7104fd5304421d3c659e3569e732994dc0efadd529278d"),
        ),
        note = "Baidu PaddleOCR PP-OCRv5 detection + Latin recognition (Slovak, Czech, English, German, ...). " +
               "Tiny footprint: runs on any phone with ~1 GB free RAM, fast (~1-3 s per page).",
    ),
    ModelAsset(
        id = "pp-ocrv5-cyrillic", kind = "ocr", engine = "onnxruntime",
        label = "Baidu PaddleOCR PP-OCRv5 Cyrillic — 14 MB, Russian/Ukrainian/Serbian",
        files = listOf(
            ModelFile("det.onnx",
                "https://huggingface.co/webnn/PP-OCRv5-ONNX/resolve/006b4419a415072fbb16a1d7d0d8548f789a8fae/ch_PP-OCRv5_det.onnx", 5, "d7fe3ea74652890722c0f4d02458b7261d9f5ae6c92904d05707c9eb155c7924"),
            ModelFile("rec.onnx",
                "https://huggingface.co/PaddlePaddle/cyrillic_PP-OCRv5_mobile_rec_onnx/resolve/2cef88145434beb8afa9dd82d77d799eb1ad7b29/inference.onnx", 8, "5371ee1ddaa7983cc62d0818d99e982b6804638c85e4f960d59a574094e172e5"),
            ModelFile("dict.txt",
                "https://huggingface.co/qefro/pp-OCRv5-6-ncnn/resolve/aa770c1e01b22010522bfaebe3f9bc4d239984fc/ppocr_keys_cyrillic.txt", 1, "b8892b531f290101a815387ec072ac5ddaa4cd355cc55d2d07979934a75dd06e"),
        ),
        note = "Baidu PaddleOCR PP-OCRv5 detection + Cyrillic recognition. Lightweight (~14 MB), CPU-friendly.",
    ),
    ModelAsset(
        id = "pp-ocrv5-ch", kind = "ocr", engine = "onnxruntime",
        label = "Baidu PaddleOCR PP-OCRv5 Chinese — 22 MB, Chinese + Latin/digits",
        files = listOf(
            ModelFile("det.onnx",
                "https://huggingface.co/webnn/PP-OCRv5-ONNX/resolve/006b4419a415072fbb16a1d7d0d8548f789a8fae/ch_PP-OCRv5_det.onnx", 5, "d7fe3ea74652890722c0f4d02458b7261d9f5ae6c92904d05707c9eb155c7924"),
            ModelFile("rec.onnx",
                "https://huggingface.co/webnn/PP-OCRv5-ONNX/resolve/006b4419a415072fbb16a1d7d0d8548f789a8fae/ch_PP-OCRv5_rec.onnx", 16, "bf66820f48fa99f779974c4df78e5274a9d8e0458c4137e8c5357e40e2c3faf2"),
            ModelFile("dict.txt",
                "https://huggingface.co/webnn/PP-OCRv5-ONNX/resolve/006b4419a415072fbb16a1d7d0d8548f789a8fae/ch_PP-OCRv5_dict.txt", 1, "d1979e9f794c464c0d2e0b70a7fe14dd978e9dc644c0e71f14158cdf8342af1b"),
        ),
        note = "Baidu PaddleOCR PP-OCRv5 Chinese recognition (18k characters, includes Latin/digits). ~22 MB.",
    ),
    )

    /**
     * Photo colorization. `deoldify-artistic` is the default (most chroma,
     * keeps the original luminance), matching the PC product.
     */
    private val colorize: List<ModelAsset> = listOf(
        ModelAsset(
            id = "deoldify-artistic", kind = "colorize", engine = "onnxruntime",
            label = "DeOldify Artistic - 243 MB (default colorizer)",
            files = listOf(
                ModelFile("deoldify_artistic.onnx",
                    "https://huggingface.co/facefusion/models-3.0.0/resolve/main/deoldify_artistic.onnx",
                    243, "9ac296cf05fecbdb604f50211f632b722402bc1f9a96ee5a8987b01c0c3c688f"),
            ),
            note = "Strongest colours, keeps the source structure. Input is grayscale RGB 0-255; " +
                   "only the chroma is taken from the model.",
        ),
        ModelAsset(
            id = "ddcolor-full", kind = "colorize", engine = "onnxruntime",
            label = "DDColor full - 435 MB (photorealistic)",
            files = listOf(
                ModelFile("ddcolor-512-fp16.onnx",
                    "https://huggingface.co/Diogo122333/ddcolor-512-fp16/resolve/main/ddcolor-512-fp16.onnx",
                    435, "1c90dd0a2f18a3ac3926373eeb8679e830b7fe2fe8aa41bfc4d59f95515459ec"),
            ),
            note = "Conservative, historically plausible colours. The app removes the " +
                   "checkpoint's red cast and smooths chroma noise before merging.",
        ),
        ModelAsset(
            id = "ddcolor-artistic", kind = "colorize", engine = "onnxruntime",
            label = "DDColor artistic - 935 MB (richer chroma)",
            files = listOf(
                ModelFile("ddcolor_artistic.onnx",
                    "https://huggingface.co/facefusion/models-3.0.0/resolve/main/ddcolor_artistic.onnx",
                    935, "adad4b897990d627e139e858e8a6552c1f99e39e49e811d21e8f591803c877f1"),
            ),
            note = "Middle ground: more colour than ddcolor-full, still grounded.",
        ),
    )

    /**
     * Neural text-to-speech voices and zero-shot voice cloning (sherpa-onnx,
     * bundled AAR). Supertonic 3 speaks 31 languages including Slovak/Czech;
     * ZipVoice clones a voice from a short reference clip (English/Chinese).
     */
    private val tts: List<ModelAsset> = listOf(
        ModelAsset(
            id = "supertonic-3-tts", kind = "tts", engine = "sherpa-onnx-tts",
            label = "Supertonic 3 TTS int8 — 148 MB, 10 voices, 31 languages (incl. Slovak)",
            files = listOf(
                ModelFile("sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2",
                    "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-supertonic-3-tts-int8-2026-05-11.tar.bz2",
                    123, "82fa96f91c4ef8abaae3a14a3f4153facf88bed821d1f7331cec2700f432c427"),
            ),
            note = "Neural multilingual TTS with 10 voices (5 female, 5 male). Speaks Slovak, Czech, " +
                   "English, German and 27 more languages. Runs on CPU in ~1 s per sentence.",
        ),
        ModelAsset(
            id = "kokoro-82m-en", kind = "tts", engine = "sherpa-onnx-tts",
            label = "Kokoro 82M INT8 – 132 MB, 28 English voices",
            files = listOf(
                ModelFile("kokoro-int8-multi-lang-v1_0.tar.bz2", "$SHERPA_TTS/kokoro-int8-multi-lang-v1_0.tar.bz2",
                    132, "986f8279096a8feeba7debbb229c9d878cb52caed46ad53279b2a0557bf121d7"),
            ),
            note = "The most popular small voice model; very natural English. Apache-2.0.",
        ),
        ModelAsset(
            id = "zipvoice-clone-en", kind = "tts", engine = "sherpa-onnx-tts",
            label = "ZipVoice Distill int8 — 163 MB, voice cloning (EN/ZH)",
            files = listOf(
                ModelFile("sherpa-onnx-zipvoice-distill-int8-zh-en-emilia.tar.bz2",
                    "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/sherpa-onnx-zipvoice-distill-int8-zh-en-emilia.tar.bz2",
                    105, "77219c8b40f4ee8d73a7f902305ff6c1128ef9b54461c41b4ca6ed890b6c2803"),
                ModelFile("vocos_24khz.onnx",
                    "https://github.com/k2-fsa/sherpa-onnx/releases/download/vocoder-models/vocos_24khz.onnx",
                    52, "bcb3b970e384161c4d634f0bb9e999ff1c471b34c9bc0b1049a5014065ed3cc0"),
                ModelFile("lexicon-en-us.txt",
                    "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/lexicon-en-us.txt",
                    6, "8b67ae549a465eee78f92ecb74644ad90c3c58ce65f19c68baf85878a10ef73a"),
            ),
            note = "Zero-shot voice cloning: record or pick a short reference clip, then synthesize " +
                   "English (or Chinese) speech in that voice. A reference transcript gives the best similarity.",
        ),
    )

    /**
     * Quantization/format confirmed from the asset itself. Anything not listed
     * stays `unknown` rather than guessing from a filename.
     */
    private val presentation: Map<String, Pair<String, String>> = mapOf(
        "whisper-large-v3-turbo" to ("FP16" to "gguf"),
        "whisper-large-v3-turbo-q5_0" to ("Q5_0" to "gguf"),
        "whisper-large-v3" to ("FP16" to "gguf"),
        "whisper-medium" to ("FP16" to "gguf"),
        "whisper-small" to ("FP16" to "gguf"),
        "whisper-base" to ("FP16" to "gguf"),
        "whisper-tiny" to ("FP16" to "gguf"),
        "whisper-large-v3-turbo-q8_0" to ("Q8_0" to "gguf"),
        "whisper-large-v3-q5_0" to ("Q5_0" to "gguf"),
        "whisper-medium-q5_0" to ("Q5_0" to "gguf"),
        "whisper-small-q8_0" to ("Q8_0" to "gguf"),
        "whisper-base-q8_0" to ("Q8_0" to "gguf"),
        "whisper-tiny-q8_0" to ("Q8_0" to "gguf"),
        "liquid-fusion-vl-2b" to ("Q4_K_M" to "gguf"),
        "smolvlm2-500m-gguf" to ("Q8_0" to "gguf"),
        "smolvlm2-2.2b-gguf" to ("Q4_K_M" to "gguf"),
        "gemma4-e2b-gguf" to ("Q4_0" to "gguf"),
        "xiaomi-ocr-0" to ("INT8" to "litertlm"),
        "lcm-sd15-onnx" to ("FP32" to "onnx"),
        "realesrgan-x4plus-ncnn" to ("unknown" to "ncnn"),
        "realesrgan-x4plus-anime-6b" to ("unknown" to "ncnn"),
        "upscayl-standard-4x" to ("unknown" to "ncnn"),
        "upscayl-lite-4x" to ("unknown" to "ncnn"),
        "upscayl-high-fidelity-4x" to ("unknown" to "ncnn"),
        "upscayl-remacri-4x" to ("unknown" to "ncnn"),
        "upscayl-ultramix-balanced-4x" to ("unknown" to "ncnn"),
        "upscayl-ultrasharp-4x" to ("unknown" to "ncnn"),
        "upscayl-digital-art-4x" to ("unknown" to "ncnn"),
        "z-image-turbo-q2-k" to ("Q2_K" to "gguf"),
        "z-image-turbo-q4-k-m" to ("Q4_K_M" to "gguf"),
        "z-image-turbo-q8-0" to ("Q8_0" to "gguf"),
        "pp-ocrv5-latin" to ("FP32" to "onnx"),
        "pp-ocrv5-cyrillic" to ("FP32" to "onnx"),
        "pp-ocrv5-ch" to ("FP32" to "onnx"),
        "deoldify-artistic" to ("unknown" to "onnx"),
        "ddcolor-full" to ("unknown" to "onnx"),
        "ddcolor-artistic" to ("unknown" to "onnx"),
        "supertonic-3-tts" to ("INT8" to "sherpa"),
        "zipvoice-clone-en" to ("INT8" to "sherpa"),
        "parakeet-tdt-0.6b-v3" to ("INT8" to "sherpa"),
        "dreamshaper-8-lcm-q8" to ("Q8_0" to "gguf"),
        "sd-turbo-q8" to ("Q8_0" to "gguf"),
        "stable-diffusion-v1-5-q8" to ("Q8_0" to "gguf"),
        "qwen3.5-0.8b" to ("Q8_0" to "gguf"),
        "qwen3.5-2b" to ("Q4_K_M" to "gguf"),
        "qwen3.5-4b" to ("Q4_K_M" to "gguf"),
        "qwen3-vl-2b" to ("Q4_K_M" to "gguf"),
        "minicpm-v-4.6" to ("Q4_K_M" to "gguf"),
        "gemma-4-e2b-vision" to ("Q4_K_M" to "gguf"),
        "pp-ocrv6-tiny" to ("FP32" to "onnx"),
        "pp-ocrv6-small" to ("FP32" to "onnx"),
        "pp-ocrv6-medium" to ("FP32" to "onnx"),
        "kokoro-82m-en" to ("INT8" to "sherpa"),
    )

    val assets: List<ModelAsset> =
        (audio + image + upscale + vlm + les + ocr + colorize + tts).map { asset ->
            presentation[asset.id]?.let { (quant, format) ->
                asset.copy(quant = quant, format = format)
            } ?: asset
        }

    val kinds: List<String> = listOf(
        "audio", "image", "upscale", "vlm", "les", "ocr", "colorize", "tts", "custom",
    )

    fun kindLabel(kind: String): String = when (kind) {
        "audio" -> "Transcription (Whisper + Qwen3-ASR)"
        "image" -> "Image generation"
        "upscale" -> "Upscale"
        "vlm" -> "Vision-language (VLM)"
        "les" -> "LLM / VLM (llama.cpp-omni)"
        "ocr" -> "OCR / Text Recognition"
        "colorize" -> "Colorization"
        "tts" -> "Text-to-speech (neural voices)"
        "custom" -> "Custom (own URL)"
        else -> kind
    }

    fun find(id: String): ModelAsset? = assets.firstOrNull { it.id == id }

    private val nameTokens = mapOf(
        "vlm" to "VLM", "vl" to "VL", "ocr" to "OCR", "tts" to "TTS",
        "gguf" to "GGUF", "onnx" to "ONNX", "ncnn" to "NCNN", "q5_0" to "Q5_0",
        "q8_0" to "Q8_0", "int8" to "INT8", "fp8" to "FP8", "v3" to "v3",
        "v2" to "v2", "2b" to "2B", "500m" to "500M", "0.8b" to "0.8B", "4b" to "4B",
        "82m" to "82M", "0.6b" to "0.6B", "e2b" to "E2B", "lcm" to "LCM", "sd" to "SD", "asr" to "ASR",
        "tdt" to "TDT", "ocrv5" to "OCRv5", "ocrv6" to "OCRv6", "pp" to "PP", "q8" to "Q8",
        "sk" to "SK", "cs" to "CS", "en" to "EN", "de" to "DE", "pl" to "PL", "hu" to "HU",
        "uk" to "UK", "es" to "ES", "fr" to "FR", "it" to "IT",
    )

    /** "whisper-large-v3-turbo-q5_0" -> "Whisper Large v3 Turbo Q5_0". */
    fun prettyName(id: String): String =
        // Split on '-' only: q5_0 / q8_0 are single tokens kept by nameTokens.
        id.split('-').filter { it.isNotBlank() }.joinToString(" ") { token ->
            nameTokens[token.lowercase()]
                ?: token.replaceFirstChar { it.uppercase(Locale.US) }
        }

    fun forImageModel(registryId: String): ModelAsset =
        assets.firstOrNull { it.kind == "image" && it.id == registryId }
            ?: assets.first { it.kind == "image" }

    fun forKind(kind: String): List<ModelAsset> = assets.filter { it.kind == kind }
}
