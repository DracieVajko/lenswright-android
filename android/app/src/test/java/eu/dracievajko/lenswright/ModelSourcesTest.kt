package eu.dracievajko.lenswright

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelSourcesTest {
    private fun file(path: String, size: Long = 1_000_000_000) = RemoteFile(path, "https://example.com/$path", size)
    private fun names(bundle: ModelBundle) = bundle.files.map { it.path }

    @Test fun weightsComeWithTheirPictureProjector() {
        val found = ModelFiles.choices(listOf(file("Qwen3.5-2B-Q4_K_M.gguf"), file("Qwen3.5-2B-Q8_0.gguf"),
            file("mmproj-BF16.gguf"), file("mmproj-F16.gguf"), file("mmproj-F32.gguf"), file("README.md")), "unsloth/Qwen3.5-2B-GGUF image-text-to-text")
        assertEquals(listOf("vlm", "vlm"), found.map { it.kind })
        assertEquals(listOf("Qwen3.5-2B-Q4_K_M.gguf", "mmproj-F16.gguf"), names(found[0]))
    }

    @Test fun textModelsAndPicturesAreToldApart() {
        assertEquals("vlm", ModelFiles.choices(listOf(file("SmolLM3-Q4_K_M.gguf")), "ggml-org/SmolLM3-3B-GGUF").single().kind)
        assertEquals("image", ModelFiles.choices(listOf(file("sd_turbo-f16-q8_0.gguf")), "Green-Sky/SD-Turbo-GGUF").single().kind)
        assertEquals("image", ModelFiles.choices(listOf(file("model.safetensors")), "someone/thing text-to-image").single().kind)
        assertEquals("audio", ModelFiles.choices(listOf(file("Qwen3-ASR-0.6B-Q8_0.gguf"), file("mmproj-Qwen3-ASR.gguf")), "ggml-org/Qwen3-ASR").single().kind)
    }

    @Test fun whatCannotRunIsNotOffered() {
        assertTrue(ModelFiles.choices(listOf(file("big-00001-of-00003.gguf"), file("model.safetensors"), file("pytorch_model.bin"),
            file("unet/model.safetensors"), file("x.param")), "someone/text-model").isEmpty())
    }

    @Test fun upscalersNeedBothFilesFromTheSameFolder() {
        val found = ModelFiles.choices(listOf(file("a/x4.param"), file("a/x4.bin"), file("b/y4.param"), file("c/y4.bin")))
        assertEquals(listOf("a/x4.param", "a/x4.bin"), names(found.single()))
        assertEquals("upscale", found.single().kind)
    }

    @Test fun speechModels() {
        assertEquals("audio", ModelFiles.choices(listOf(file("ggml-small.bin"))).single().kind)
        assertEquals("tts", ModelFiles.choices(listOf(file("vits-coqui-sk-cv.tar.bz2"))).single().kind)
        val unusable = listOf("vits-piper-sk_SK-lili-medium.tar.bz2", "matcha-icefall-en_US-ljspeech.tar.bz2",
            "sherpa-onnx-v2.0.0-linux-x64-shared.tar.bz2", "sherpa-onnx-v2.0.0-android.tar.bz2")
        assertTrue(ModelFiles.choices(unusable.map { file(it) }, "k2-fsa/sherpa-onnx tts asr").isEmpty())
        val parakeet = ModelFiles.choices(listOf(file("encoder.onnx"), file("encoder.int8.onnx"), file("decoder.int8.onnx"),
            file("joiner.int8.onnx"), file("tokens.txt")), "someone/parakeet-v3 automatic-speech-recognition").single()
        assertEquals("parakeet-v3", parakeet.name)
        assertEquals(listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt"), names(parakeet))
    }

    @Test fun linksAndNamesOfRepositories() {
        val hf = ModelSources.Site.HUGGING_FACE
        assertEquals("a/b", ModelSources.repoIn(hf, " https://huggingface.co/a/b/tree/main?x=1 "))
        assertEquals("a/b.c", ModelSources.repoIn(hf, "a/b.c"))
        assertEquals("k2-fsa/sherpa-onnx", ModelSources.repoIn(ModelSources.Site.GITHUB, "https://github.com/k2-fsa/sherpa-onnx.git"))
        assertNull(ModelSources.repoIn(hf, "qwen 3.5"))
        assertNull(ModelSources.repoIn(hf, "https://example.com/a/b"))
        assertNull(ModelSources.repoIn(hf, "../.."  + "/x"))
    }

    @Test fun aPastedReleaseLinkOpensThatRelease() {
        assertEquals("tts-models", ModelSources.releaseIn("https://github.com/k2-fsa/sherpa-onnx/releases/tag/tts-models"))
        assertEquals("", ModelSources.releaseIn("https://github.com/k2-fsa/sherpa-onnx/releases"))
    }

    @Test fun answersOfTheSites() {
        val hf = ModelSources.huggingFaceFiles("a/b", org.json.JSONObject(
            """{"sha":"abc","siblings":[{"rfilename":"dir/my file.gguf","size":5,"lfs":{"sha256":"ff"}}]}""")).single()
        assertEquals(RemoteFile("dir/my file.gguf", "https://huggingface.co/a/b/resolve/abc/dir/my%20file.gguf", 5, "ff"), hf)
        val gh = ModelSources.releaseFiles(org.json.JSONArray(
            """[{"assets":[{"name":"m.gguf","browser_download_url":"https://github.com/a/b/m.gguf","size":7,"digest":"sha256:ee"}]}]""")).single()
        assertEquals("ee", gh.sha256)
    }

    @Test fun ocrDictionaryOfPaddle() {
        val yml = listOf("PostProcess:", "  character_dict:", "  - '!'", "  - '\"'", "  - ''''", "  - \\", "  - ľ", "  - \"\\u3000\"", "Other: 1")
        assertEquals(listOf("!", "\"", "'", "\\", "ľ", "\u3000"), PpOcrOnnxEngine.yamlDictionary(yml))
    }

    @Test fun speechIsCutIntoSentences() {
        val cues = SherpaAsrEngine.sentences(listOf(" Do", "brý", " deň", ".", " A", "hoj"), listOf(0.1f, 0.2f, 0.5f, 0.9f, 1.5f, 1.7f), 2.0)
        assertEquals(listOf("Dobrý deň.", "Ahoj"), cues.map { it.third })
        assertEquals(1.5, cues[0].second, 0.01)
    }
}
