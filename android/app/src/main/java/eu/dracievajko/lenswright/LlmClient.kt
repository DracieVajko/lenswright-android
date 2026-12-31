package eu.dracievajko.lenswright

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Minimal OpenAI-compatible client for cleaning up transcripts with the
 * provider the user configured. Blocking: never call it on the main thread.
 */
object LlmClient {
    private const val TAG = "LlmClient"
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        // A redirect would take the key and the text to a server that the user did not choose.
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /** For the list of models: a program that is off should not keep the user waiting. */
    private val quick = client.newBuilder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS).build()

    /** Whether a provider is selected and has everything it needs. */
    fun isConfigured(): Boolean = endpoint() != null && AppConfig.llmModel.isNotBlank() && !keyWouldLeak()

    /** A key is only sent over https:// or to a program in this phone: on plain http anyone in the network can read it. */
    fun keyWouldLeak(address: String = base(), key: String = AppConfig.llmApiKey): Boolean =
        key.isNotBlank() && !address.startsWith("https://", ignoreCase = true) &&
            runCatching { URI(address).host?.lowercase() }.getOrNull() !in setOf("localhost", "127.0.0.1", "[::1]")

    private fun base(): String =
        AppConfig.llmBaseUrl.trim().ifBlank { LlmProvider.fromKey(AppConfig.llmProvider).usualUrl() }.trimEnd('/')

    /** Chat-completions URL of the selected provider, or null when it is off or incomplete. */
    fun endpoint(path: String = "chat/completions"): String? {
        if (LlmProvider.fromKey(AppConfig.llmProvider) == LlmProvider.NONE) return null
        val base = base()
        if (!base.startsWith("https://") && !base.startsWith("http://")) return null
        // An address with a version in it (/v1, /v1beta/openai) is complete.
        return if (base.contains(Regex("/v\\d+[a-z]*(/|$)"))) "$base/$path" else "$base/v1/$path"
    }

    /** Names of the models, the loaded ones first; the failure says what is wrong. Blocking. */
    fun models(): Result<List<String>> = runCatching {
        val url = endpoint("models") ?: throw IOException("no address")
        val request = authorized(Request.Builder().url(url))
        if (AppConfig.llmProvider == LlmProvider.ANTHROPIC.key) {
            // Its list of models does not take the OpenAI form of the key.
            request.header("x-api-key", AppConfig.llmApiKey.trim()).header("anthropic-version", "2023-06-01")
        }
        quick.newCall(request.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            parseModels(resp.body!!.string())
        }
    }

    fun parseModels(body: String): List<String> {
        val rows = JSONObject(body).getJSONArray("data")
        return (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
            .filter { it.optString("id").isNotBlank() }
            .sortedByDescending { it.optBoolean("loaded") }
            .map { it.optString("id").removePrefix("models/") }
    }

    private fun authorized(request: Request.Builder): Request.Builder {
        val key = AppConfig.llmApiKey.trim()
        if (keyWouldLeak()) throw IOException("the key is not sent over plain http")
        return if (key.isEmpty()) request else request.header("Authorization", "Bearer $key")
    }

    /** Characters of input that fit next to the reserved answer (about 3 per token). */
    fun maxInputChars(): Int =
        ((AppConfig.llmMaxContextTokens - AppConfig.llmOutputReserve) * 3).coerceAtLeast(500)

    /** Generate a completion. Returns null when no provider is set or the call failed. */
    fun complete(prompt: String, systemPrompt: String = "", maxTokens: Int = AppConfig.llmOutputReserve): String? {
        val url = endpoint() ?: return null
        val model = AppConfig.llmModel.trim()
        if (model.isBlank()) return null

        val messages = JSONArray()
        if (systemPrompt.isNotBlank()) {
            messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
        }
        messages.put(JSONObject().put("role", "user").put("content", prompt))

        val body = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("max_tokens", maxTokens.coerceAtLeast(16))
            .put("temperature", 0.3)
            .toString()

        return try {
            val request = authorized(Request.Builder().url(url).post(body.toRequestBody("application/json".toMediaType())))
            client.newCall(request.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    // The provider's error body may repeat the prompt: log the code only.
                    Log.w(TAG, "HTTP ${resp.code}")
                    return null
                }
                JSONObject(resp.body!!.string())
                    .getJSONArray("choices")
                    .getJSONObject(0)
                    .getJSONObject("message")
                    .getString("content")
                    .trim()
                    .takeIf { it.isNotBlank() && !it.contains('\uFFFD') }
            }
        } catch (e: Exception) {
            Log.w(TAG, "complete failed: ${e.message}")
            null
        }
    }

    /** Split at sentence ends, then at spaces, so no chunk exceeds [limit] characters. */
    fun split(text: String, limit: Int = maxInputChars()): List<String> {
        val chunks = mutableListOf<String>()
        var remaining = text.trim()
        while (remaining.length > limit) {
            var cut = remaining.lastIndexOf(". ", limit - 1)
            if (cut < limit / 2) cut = remaining.lastIndexOf(" ", limit - 1)
            if (cut < limit / 2) cut = limit - 1
            chunks.add(remaining.substring(0, cut + 1).trim())
            remaining = remaining.substring(cut + 1).trim()
        }
        if (remaining.isNotEmpty()) chunks.add(remaining)
        return chunks
    }
}
