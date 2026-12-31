package eu.dracievajko.lenswright

import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** What must be the same on the phone and on the PC. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ParityTest {
    private val prefs = AppConfig.prefs(RuntimeEnvironment.getApplication())

    @After fun reset() {
        prefs.edit().clear().commit()
        AppConfig.load(prefs)
    }

    @Test fun textProgramsAreTheOnesOfThePc() {
        assertEquals(listOf("none", "unsloth", "lmstudio", "ollama", "llamacpp", "colibri", "strata", "openai", "anthropic",
            "mistral", "gemini", "custom"), LlmProvider.entries.map { it.key })
        assertEquals("http://192.168.1.5:11434/v1", LlmProvider.OLLAMA.usualUrl("http://192.168.1.5:8101"))
        assertEquals("", LlmProvider.OLLAMA.usualUrl(""))
        assertEquals("https://api.openai.com/v1", LlmProvider.OPENAI.usualUrl("http://192.168.1.5:8101"))
        AppConfig.llmProvider = "gemini"
        assertEquals("https://generativelanguage.googleapis.com/v1beta/openai/chat/completions", LlmClient.endpoint())
        AppConfig.llmProvider = "custom"
        AppConfig.llmBaseUrl = "http://10.0.0.2:5000"
        assertEquals("http://10.0.0.2:5000/v1/models", LlmClient.endpoint("models"))
    }

    @Test fun aKeyNeverTravelsUnencrypted() {
        assertTrue(LlmClient.keyWouldLeak("http://192.168.1.5:1234/v1", "k"))
        assertTrue(LlmClient.keyWouldLeak("http://localhost.example.com/v1", "k"))
        assertTrue(LlmClient.keyWouldLeak("http://127.0.0.1@example.com/v1", "k"))
        assertFalse(LlmClient.keyWouldLeak("http://192.168.1.5:1234/v1", ""))
        assertFalse(LlmClient.keyWouldLeak("http://127.0.0.1:1234/v1", "k"))
        assertFalse(LlmClient.keyWouldLeak("https://api.openai.com/v1", "k"))
        AppConfig.llmProvider = "custom"
        AppConfig.llmBaseUrl = "http://192.0.2.1:1/v1"
        AppConfig.llmModel = "m"
        AppConfig.llmApiKey = "k"
        assertFalse(LlmClient.isConfigured())
        assertNull(LlmClient.complete("hello"))
        assertTrue(LlmClient.models().exceptionOrNull()!!.message!!.contains("plain http"))
    }

    @Test fun aRedirectDoesNotTakeTheKey() {
        val visited = java.util.concurrent.atomic.AtomicBoolean()
        fun freePort() = java.net.ServerSocket(0).use { it.localPort }
        val port = freePort()
        val otherPort = freePort()
        val other = embeddedServer(CIO, host = "127.0.0.1", port = otherPort) {
            routing { get("/v1/models") { visited.set(true); call.respondText("""{"data":[]}""") } }
        }.start()
        val first = embeddedServer(CIO, host = "127.0.0.1", port = port) {
            routing { get("/v1/models") { call.respondRedirect("http://127.0.0.1:$otherPort/v1/models") } }
        }.start()
        try {
            AppConfig.llmProvider = "anthropic"
            AppConfig.llmBaseUrl = "http://127.0.0.1:$port/v1"
            AppConfig.llmApiKey = "k"
            assertEquals("HTTP 302", LlmClient.models().exceptionOrNull()?.message)
            assertFalse(visited.get())
        } finally { other.stop(0, 0); first.stop(0, 0) }
    }

    @Test fun everyProviderKeepsItsOwnKey() {
        AppConfig.selectProvider(prefs, "openai")
        prefs.edit().putString(AppConfig.KEY_LLM_API_KEY, "first").commit()
        AppConfig.llmApiKey = "first"
        AppConfig.selectProvider(prefs, "custom")
        assertEquals("", AppConfig.llmApiKey)
        AppConfig.selectProvider(prefs, "none")
        AppConfig.selectProvider(prefs, "openai")
        assertEquals("first", AppConfig.llmApiKey)
        AppConfig.load(prefs)
        assertEquals("first", AppConfig.llmApiKey)
        assertEquals("a key is stored once", 1, prefs.all.values.count { it == "first" })
    }

    @Test fun aPhotoKeepsItsShape() {
        assertEquals(512 to 384, Images.workSize(4000, 3000))
        assertEquals(256 to 512, Images.workSize(1080, 2400))
        assertEquals(512 to 512, Images.workSize(-1, -1))
    }

    @Test fun loadedModelsComeFirst() =
        assertEquals(listOf("b", "a"), LlmClient.parseModels("""{"data":[{"id":"a"},{"id":"b","loaded":true},{"id":""}]}"""))

    @Test fun voicesOfThePcHaveNames() {
        val voices = VoiceScreen.parse(JSONObject("""{"voices":[{"id":"system","label":"System voice","source":"device"},{"id":"x","name":"Eva","source":"cloned"},{}]}"""), true)
        assertEquals(listOf("System voice", "Eva"), voices.map { it.label })
    }

    @Test fun finishedModelComesOnlyFromThePc() {
        val pc = "http://192.168.1.5:8101"
        val new = ModelFile3d.of(JSONObject("""{"output":{"path":"model/cup.glb","picture":"/v1/outputs/model/cup.png"},"artifact":{"path":"model/cup.stl","url":"/v1/outputs/model/cup.stl"}}"""), pc, "stl")!!
        assertEquals("$pc/v1/outputs/model/cup.stl", new.url)
        assertEquals("cup.stl", new.name)
        assertEquals("$pc/v1/outputs/model/cup.png", new.picture)
        val old = ModelFile3d.of(JSONObject("""{"output":{"path":"model/cup.glb"}}"""), pc, "stl")!!
        assertEquals("$pc/v1/outputs/model/cup.stl", old.url)
        assertNull(old.picture)
        assertNull(ModelFile3d.of(JSONObject("""{"artifact":{"url":"@evil.example/v1/outputs/x.glb"}}"""), pc, "glb"))
        assertNull(ModelFile3d.of(JSONObject("""{"artifact":{"url":"/v1/outputs/../settings"}}"""), pc, "glb"))
        assertNull(ModelFile3d.of(JSONObject("""{"artifact":{"url":"/v1/outputs/%2e%2e/settings"}}"""), pc, "glb"))
        val dots = ModelFile3d.of(JSONObject("""{"artifact":{"url":"/v1/outputs/model/1_Stojan_na_telefón..._s.glb"}}"""), pc, "glb")!!
        assertEquals("$pc/v1/outputs/model/1_Stojan_na_telef%C3%B3n..._s.glb", dots.url)
        assertNull(ModelFile3d.of(JSONObject(), pc, "glb"))
    }

    @Test fun modelsThatCannotRunAreMarked() {
        val hidden = ModelDownloader(RuntimeEnvironment.getApplication()).allAssets().filter { !it.runsOnDevice }.map { it.id }
        assertTrue(hidden.toString(), hidden.containsAll(listOf("z-image-turbo-q2-k", "z-image-turbo-q4-k-m", "z-image-turbo-q8-0")))
        assertTrue(hidden.toString(), hidden.none { it.startsWith("whisper") || it.startsWith("qwen3-asr") || it.startsWith("parakeet") })
    }
}
