package eu.dracievajko.lenswright

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.request.uri
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.ServerSocket
import java.util.Collections

/** The real phone server in front of a stand-in for the PC. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RemoteProxyTest {
    private val context: android.content.Context = RuntimeEnvironment.getApplication()
    private val seen: MutableList<String> = Collections.synchronizedList(ArrayList())
    private lateinit var pc: ApplicationEngine
    private lateinit var phone: ApiServer
    private var phoneUrl = ""
    private var pcUrl = ""

    private fun freePort() = ServerSocket(0).use { it.localPort }

    @Before fun start() {
        val pcPort = freePort()
        val phonePort = freePort()
        pcUrl = "http://127.0.0.1:$pcPort"
        phoneUrl = "http://127.0.0.1:$phonePort"
        pc = embeddedServer(CIO, host = "127.0.0.1", port = pcPort) {
            routing {
                get("/healthz") { call.respondText("{}") }
                post("/v1/images/upscale") {
                    seen += call.receiveText()
                    call.respondText("""{"error":"scale","detail":"scale"}""", ContentType.Application.Json, HttpStatusCode.BadRequest)
                }
                post("/v1/images/colorize") {
                    seen += call.receiveText()
                    call.respondText("""{"error":"not here","platform":"pc"}""", ContentType.Application.Json, HttpStatusCode.ServiceUnavailable)
                }
                post("/v1/audio/transcriptions") {
                    call.receiveText()
                    call.respondText("""{"id":"pc-job","state":"queued"}""", ContentType.Application.Json, HttpStatusCode.Accepted)
                }
                post("/v1/3d/generate") {
                    seen += call.receiveText()
                    call.respondText("""{"error":"no Blender","missing":{"kind":"program"}}""", ContentType.Application.Json, HttpStatusCode.ServiceUnavailable)
                }
                head("/v1/outputs/a.png") { call.respondText("", status = HttpStatusCode.Accepted) }
                get("/v1/jobs/pc-job") { call.respondText("""{"id":"pc-job","state":"running","percent":40,"text":"one"}""") }
                route("{...}") {
                    handle {
                        seen += call.request.uri
                        call.respondText("""{"error":"not found"}""", ContentType.Application.Json, HttpStatusCode.NotFound)
                    }
                }
            }
        }.start()
        phone = ApiServer(ModelManager(), ModelDownloader(context), context)
        phone.start(port = phonePort)
        AppConfig.endpointProfilesJson = EndpointProfiles.encode(listOf(EndpointProfile(name = "PC", baseUrl = pcUrl)))
        AppConfig.connectionMode = "auto"
    }

    @After fun stop() {
        AppConfig.connectionMode = "local"
        AppConfig.endpointProfilesJson = ""
        phone.stop()
        pc.stop(0, 0)
        RemoteProxy.knowsJob = { AudioJobs[it] != null }
    }

    private fun leftovers() = context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("forward-") }.map(File::getName)

    @Test fun autoModeFallsBackWithTheWholeBody() {
        // Not JSON the phone can use, but only the phone answers "invalid image base64" or "not downloaded".
        val body = JSONObject().put("image", "x".repeat(300_000))
        val reply = ApiClient.post("$phoneUrl/v1/images/colorize", body)
        assertEquals("the PC was asked first", 1, seen.size)
        assertFalse(reply.text, reply.text.contains("platform"))
        // With an empty body the phone would say that the picture is missing.
        assertFalse(reply.text, reply.text.contains("image required"))
        assertTrue(reply.code != 0)
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test fun aCancelledUploadStopsAndThePhoneDoesNotTakeItOver() {
        val received = java.util.concurrent.atomic.AtomicLong()
        val ended = java.util.concurrent.CountDownLatch(1)
        val ports = java.util.concurrent.CompletableFuture<Pair<Int, Int>>()
        val left = java.util.concurrent.atomic.AtomicBoolean(false)
        val closed = java.util.concurrent.CountDownLatch(1)
        val before = HangUp.find
        // A PC on a slow network: it answers the probe and then reads little by little.
        val slow = ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        val reader = Thread {
            runCatching {
                slow.accept().use { socket ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = socket.getInputStream().read(buffer)
                        if (read < 0) break
                        received.addAndGet(read.toLong())
                        Thread.sleep(20)
                    }
                }
            }
            ended.countDown()
        }.apply { isDaemon = true; start() }
        try {
            HangUp.find = { local, remote ->
                ports.complete(local to remote)
                object : HangUp.Line {
                    override fun left() = left.get()
                    override fun close() = closed.countDown()
                }
            }
            AppConfig.endpointProfilesJson = EndpointProfiles.encode(
                listOf(EndpointProfile(name = "PC", baseUrl = "http://127.0.0.1:${slow.localPort}")))
            AppConfig.connectionMode = "remote"
            val size = 40_000_000
            val caller = java.net.Socket("127.0.0.1", phoneUrl.substringAfterLast(':').toInt())
            caller.getOutputStream().apply {
                write("POST /v1/images/colorize HTTP/1.1\r\nHost: ${phoneUrl.removePrefix("http://")}\r\nContent-Type: application/json\r\nContent-Length: $size\r\nConnection: close\r\n\r\n".toByteArray())
                write(ByteArray(size))
                flush()
            }
            val seenPorts = ports.get(20, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals(phoneUrl.substringAfterLast(':').toInt() to caller.localPort, seenPorts)
            assertEquals("the upload has started", 1, leftovers().size)
            caller.close()
            left.set(true)
            assertTrue("the connection to the PC ended", ended.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue("sent ${received.get()}", received.get() < size)
            assertTrue(closed.await(5, java.util.concurrent.TimeUnit.SECONDS))
            for (i in 1..50) if (leftovers().isNotEmpty()) Thread.sleep(100)
            assertEquals(emptyList<String>(), leftovers())
        } finally {
            HangUp.find = before
            slow.close()
            reader.join(2000)
        }
    }

    @Test fun anEmptyPictureIsStillReportedByThePhone() {
        val reply = ApiClient.post("$phoneUrl/v1/images/colorize", JSONObject())
        assertEquals(400, reply.code)
        assertTrue(reply.text, reply.text.contains("image required"))
    }

    @Test fun aWrongRequestIsNotRepeatedOnThePhone() {
        val reply = ApiClient.post("$phoneUrl/v1/images/upscale", JSONObject().put("image", "x"))
        assertEquals(400, reply.code)
        assertEquals("scale", reply.json?.optString("error"))
        assertEquals(emptyList<String>(), leftovers())
    }

    @Test fun remoteModeReturnsTheAnswerOfThePc() {
        AppConfig.connectionMode = "remote"
        val reply = ApiClient.post("$phoneUrl/v1/images/colorize", JSONObject().put("image", "x"))
        assertEquals(reply.text, 503, reply.code)
        assertEquals("pc", reply.json?.optString("platform"))
    }

    @Test fun phoneFeaturesNeverReachThePc() {
        for (mode in listOf("auto", "remote")) {
            AppConfig.connectionMode = mode
            assertTrue(ApiClient.get("$phoneUrl/v1/mcp/servers").json!!.has("servers"))
            assertTrue(ApiClient.get("$phoneUrl/v1/audio/voices?on=phone").json!!.has("voices"))
            assertEquals(404, ApiClient.get("$phoneUrl/v1/tasks/nothing").code)
        }
        assertEquals(emptyList<String>(), seen)
    }

    @Test fun aJobOfThePcIsNotForgottenWhenThePcIsSilent() {
        val accepted = ApiClient.post("$phoneUrl/v1/audio/transcriptions", JSONObject())
        assertEquals(accepted.text, 202, accepted.code)
        assertEquals("one", ApiClient.get("$phoneUrl/v1/jobs/pc-job").json?.optString("text"))
        pc.stop(0, 0)
        // 404 would tell the screen that the transcript is lost.
        assertEquals(502, ApiClient.get("$phoneUrl/v1/jobs/pc-job").code)
        assertEquals(404, ApiClient.get("$phoneUrl/v1/jobs/unknown").code)
    }

    @Test fun aLostJobOfThePcIsReportedAsLost() {
        ApiClient.post("$phoneUrl/v1/audio/transcriptions", JSONObject())
        assertEquals(200, ApiClient.get("$phoneUrl/v1/jobs/pc-job").code)
        // The answer of the PC, not "remote server unavailable".
        assertEquals(404, ApiClient.get("$phoneUrl/v1/jobs/pc-job/outputs").code)
    }

    @Test fun aModelIsOrderedFromThePcOnlyOnce() {
        val reply = ApiClient.post("$phoneUrl/v1/3d/generate", JSONObject().put("prompt", "cup"))
        assertEquals(503, reply.code)
        assertEquals("no Blender", reply.json?.optString("error"))
        assertEquals(1, seen.size)
    }

    @Test fun headHasNoBody() {
        AppConfig.connectionMode = "remote"
        val conn = java.net.URL("$phoneUrl/v1/outputs/a.png").openConnection() as java.net.HttpURLConnection
        conn.requestMethod = "HEAD"
        assertEquals(202, conn.responseCode)
    }

    @Test fun theTokenOfThePcStaysWithThePc() {
        AppConfig.pcToken = "secret-of-the-pc"
        val other = ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        try {
            other.soTimeout = 4000
            AppConfig.connectionMode = "remote"
            java.net.Socket("127.0.0.1", phoneUrl.substringAfterLast(':').toInt()).use { socket ->
                socket.soTimeout = 10000
                socket.getOutputStream().write("GET @127.0.0.1:${other.localPort}/x HTTP/1.1\r\nHost: ${phoneUrl.removePrefix("http://")}\r\nConnection: close\r\n\r\n".toByteArray())
                val visited = java.util.concurrent.CompletableFuture.supplyAsync { runCatching { other.accept().close() }.isSuccess }
                val answer = socket.getInputStream().bufferedReader().readLine().orEmpty()
                assertTrue(answer, answer.contains(" 502"))
                assertFalse("the phone went to another server", visited.get())
            }
        } finally {
            other.close()
            AppConfig.pcToken = ""
        }
    }

    @Test fun whoAnswers() {
        for (path in listOf("/v1/audio/voices/clone", "/v1/audio/voices/abc", "/v1/documents/create", "/v1/text/summarize",
            "/v1/text/summarize/status", "/v1/mcp/servers/1/test", "/v1/les/generate", "/v1/video/analyze", "/v1/tasks/1/cancel"))
            assertTrue(path, RemoteProxy.isLocalOnly(path, "POST"))
        for (path in listOf("/v1/audio/voices", "/v1/tasks", "/v1/tasks/1/run", "/v1/images/ocr", "/v1/videos/upscale", "/v1/documents/extract"))
            assertFalse(path, RemoteProxy.isLocalOnly(path))
        assertFalse(RemoteProxy.isLocalOnly("/v1/tasks/1", "DELETE"))
        assertTrue(RemoteProxy.phoneTakesOver(503, """{"error":"x","missing":{"kind":"model"}}""".toByteArray()))
        assertFalse(RemoteProxy.phoneTakesOver(503, """{"error":"busy"}""".toByteArray()))
        assertFalse(RemoteProxy.phoneTakesOver(503, "busy".toByteArray()))
        assertFalse(RemoteProxy.phoneTakesOver(400, """{"platform":"pc"}""".toByteArray()))
    }
}
