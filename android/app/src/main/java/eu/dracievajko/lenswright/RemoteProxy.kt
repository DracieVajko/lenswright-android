package eu.dracievajko.lenswright

import android.util.Log
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.ApplicationReceivePipeline
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.uri
import io.ktor.server.response.respondBytes
import io.ktor.util.cio.readChannel
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Forwards requests to a remote PC server when the app is in remote mode.
 * Used when AppConfig.connectionMode is "remote" or "auto" (fallback).
 */
object RemoteProxy {
    enum class ForwardStatus { NOT_CONFIGURED, FORWARDED, FAILED }

    /** @param body the request body, kept so that the phone can still read it after a [ForwardStatus.FAILED] try */
    class ForwardOutcome(val status: ForwardStatus, val error: String? = null, private val body: File? = null) {
        /** Give the phone's own route the body that the try on the PC has already used up. */
        fun replay(call: ApplicationCall) {
            val file = body ?: return
            call.request.pipeline.intercept(ApplicationReceivePipeline.Before) { value ->
                if (value is ByteReadChannel) proceedWith(file.readChannel())
            }
        }

        fun close() { body?.delete() }
    }

    private const val TAG = "RemoteProxy"

    /** Hop-by-hop headers, plus credentials that belong to the phone, not to the PC. */
    private val DROPPED_HEADERS = listOf(
        HttpHeaders.Host, HttpHeaders.ContentLength, HttpHeaders.Connection, HttpHeaders.TransferEncoding,
        HttpHeaders.Expect, HttpHeaders.AcceptEncoding, HttpHeaders.Authorization, HttpHeaders.Cookie, HttpHeaders.Origin, "Referer",
    )

    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        // The PC answers only when the work is done; the usual 10 seconds ended every longer job.
        .readTimeout(ApiClient.LONG_MS.toLong(), TimeUnit.MILLISECONDS)
        .build()

    fun isRemoteMode(): Boolean =
        AppConfig.connectionMode == "remote" && AppConfig.activeBaseUrl().isNotBlank()

    fun isAutoMode(): Boolean =
        AppConfig.connectionMode == "auto" && AppConfig.activeBaseUrl().isNotBlank()

    /**
     * Status, settings and live sessions always describe this phone. In
     * particular the watchdog asks /healthz: forwarding it restarted the phone
     * server every two minutes whenever the PC was off.
     */
    private val LOCAL_ONLY = setOf("/", "/health", "/healthz", "/v1/settings", "/v1/doctor", "/v1/device/profile")

    /** Features that the PC server does not have. */
    private val PHONE_FEATURES = listOf(
        "/v1/audio/voices/{}", "/v1/documents/create", "/v1/text/summarize", "/v1/text/summarize/{...}",
        "/v1/mcp/{...}", "/v1/les/{...}", "/v1/video/analyze", "/v1/tasks/{}/cancel",
    )

    /** Jobs of this phone, set by the server; they are followed here even when the PC answers again. */
    @Volatile var knowsJob: (String) -> Boolean = { AudioJobs[it] != null }

    private fun jobId(path: String): String? =
        path.removePrefix("/v1/jobs/").takeIf { it != path }?.substringBefore('/')?.ifEmpty { null }

    fun isLocalOnly(path: String, method: String = "GET"): Boolean =
        path in LOCAL_ONLY || path.startsWith("/v1/live/") || path.startsWith("/v1/realtime") ||
            PHONE_FEATURES.any { ParityFallback.matches(it, path) } ||
            // The PC uses the same address for its scheduled tasks, but it never reads one task.
            (method == "GET" && ParityFallback.matches("/v1/tasks/{}", path)) ||
            jobId(path)?.let { knowsJob(it) } == true

    fun shouldForward(path: String, method: String = "GET"): Boolean =
        !isLocalOnly(path, method) && (isRemoteMode() || isAutoMode())

    private val pcJobs: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())

    /** A job that the PC accepted: when the PC is silent for a moment, the phone must not call it unknown. */
    fun isPcJob(path: String): Boolean = jobId(path)?.let { it in pcJobs } == true

    /** Only the PC can answer this, so the phone must neither replace the answer nor repeat the work. */
    fun isPcOnly(path: String): Boolean = path.startsWith("/v1/3d/") || isPcJob(path)

    private fun rememberJob(status: Int, body: ByteArray) {
        if (status != 202) return
        val id = json(body)?.optString("id").orEmpty()
        if (id.isEmpty()) return
        synchronized(pcJobs) {
            pcJobs += id
            while (pcJobs.size > 100) pcJobs.remove(pcJobs.first())
        }
    }

    private fun json(body: ByteArray): JSONObject? = runCatching { JSONObject(String(body)) }.getOrNull()

    /**
     * In auto mode the phone takes over when the PC does not have the feature
     * or the model. Anything else, such as a wrong request, is the answer.
     */
    fun phoneTakesOver(status: Int, body: ByteArray): Boolean = when (status) {
        404 -> true
        503 -> json(body)?.let { it.optString("platform") == "pc" || it.has("missing") } == true
        else -> false
    }

    @Volatile private var probedUrl = ""
    @Volatile private var probedAt = 0L
    @Volatile private var probedOk = false

    /** Auto mode asks first whether the PC answers, so a PC that is off costs no upload. */
    private suspend fun pcReachable(base: String): Boolean {
        val now = System.currentTimeMillis()
        if (probedUrl == base && now - probedAt < 10_000) return probedOk
        val ok = withContext(Dispatchers.IO) {
            runCatching {
                val conn = java.net.URL("$base/healthz").openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 1500
                conn.readTimeout = 1500
                conn.instanceFollowRedirects = false
                try { conn.responseCode in 200..299 } finally { conn.disconnect() }
            }.getOrDefault(false)
        }
        probedUrl = base; probedAt = now; probedOk = ok
        return ok
    }

    /** On disk, not in memory: a recording can have hundreds of MB. */
    private suspend fun store(channel: ByteReadChannel, dir: File): File = withContext(Dispatchers.IO) {
        val file = File.createTempFile("forward-", ".body", dir)
        try {
            file.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = channel.readAvailable(buffer, 0, buffer.size)
                    if (read == -1) break
                    total += read
                    if (total > MAX_REQUEST_BYTES) throw RequestTooLarge(MAX_REQUEST_BYTES)
                    out.write(buffer, 0, read)
                }
            }
            file
        } catch (e: Throwable) {
            file.delete()
            throw e
        }
    }

    /** The answer of the PC. When the caller hangs up, the connection to the PC ends too. */
    private suspend fun untilHangUp(call: ApplicationCall, toPc: Call): Triple<Int, String?, ByteArray> = coroutineScope {
        val left = AtomicBoolean(false)
        val watch = launch(Dispatchers.IO) {
            HangUp.await(call.request.local.localPort, call.request.local.remotePort)
            left.set(true)
            toPc.cancel()
        }
        try {
            runInterruptible(Dispatchers.IO) {
                toPc.execute().use { Triple(it.code, it.header(HttpHeaders.ContentType), it.body!!.bytes()) }
            }
        } catch (e: IOException) {
            // Not a failure of the PC: the phone must not take the work over for nobody.
            if (left.get()) throw CancellationException("the caller has hung up")
            throw e
        } finally {
            watch.cancel()
        }
    }

    /** Forward a request to the remote PC server. The caller closes the outcome. */
    suspend fun forward(call: ApplicationCall, tempDir: File): ForwardOutcome {
        val host = AppConfig.activeBaseUrl()
        if (host.isBlank()) return ForwardOutcome(ForwardStatus.NOT_CONFIGURED)
        if (!host.startsWith("http://") && !host.startsWith("https://")) {
            return ForwardOutcome(
                ForwardStatus.FAILED,
                "remote host must start with http:// or https://",
            )
        }
        // "@other.host/x" would turn the address of the PC into a user name of another server.
        if (!call.request.uri.startsWith("/")) return ForwardOutcome(ForwardStatus.FAILED, "the path must start with /")
        val auto = isAutoMode()
        if (auto && !pcReachable(host)) {
            return ForwardOutcome(ForwardStatus.FAILED, "PC is not reachable")
        }
        val url = host + call.request.uri
        val method = call.request.httpMethod
        val body = if (method == HttpMethod.Get || method == HttpMethod.Head || method == HttpMethod.Delete) null
            else store(call.request.receiveChannel(), tempDir)
        var keep = false
        val (status, type, respBytes) = try {
            val request = Request.Builder().url(url).apply {
                call.request.headers.forEach { key, values ->
                    // The body carries its own type.
                    if (key.equals(HttpHeaders.ContentType, ignoreCase = true) ||
                        DROPPED_HEADERS.any { it.equals(key, ignoreCase = true) }) return@forEach
                    values.forEach { addHeader(key, it) }
                }
                val pcToken = AppConfig.tokenFor(url)
                if (pcToken.isNotBlank()) header(HttpHeaders.Authorization, "Bearer $pcToken")
                method(method.value, body?.asRequestBody(call.request.headers[HttpHeaders.ContentType]?.toMediaTypeOrNull()))
            }.build()
            val answer = untilHangUp(call, client.newCall(request))
            if (auto && !isPcOnly(call.request.path()) && phoneTakesOver(answer.first, answer.third)) {
                keep = true
                return ForwardOutcome(ForwardStatus.FAILED, "the PC does not have ${call.request.path()}", body)
            }
            answer
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "forward failed: ${e.message}", e)
            keep = true
            return ForwardOutcome(
                ForwardStatus.FAILED,
                e.message ?: e.javaClass.simpleName,
                body,
            )
        } finally {
            if (!keep) body?.delete()
        }
        // Outside the try: when the caller has hung up, the phone must not do the finished work again.
        rememberJob(status, respBytes)
        call.respondBytes(respBytes, contentType = type?.let { runCatching { ContentType.parse(it) }.getOrNull() },
            status = HttpStatusCode.fromValue(status))
        return ForwardOutcome(ForwardStatus.FORWARDED)
    }
}
