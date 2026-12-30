package eu.dracievajko.lenswright

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.ConcurrentHashMap

/** One transcript that runs in the background. */
class AudioJob(val id: String, val source: String) {
    @Volatile var state = "queued"  // queued | running | cancelling | done | error | cancelled
    @Volatile var percent = 0
    @Volatile var message = ""
    @Volatile var error = ""
    @Volatile var text = ""
    @Volatile var cancel = false
    @Volatile var outputs: List<Map<String, Any>> = emptyList()
    /** The same answer a request without "background" gets. */
    @Volatile var result: Map<String, Any?>? = null
    val started = System.currentTimeMillis()
    @Volatile var finished = 0L

    val active get() = state == "queued" || state == "running" || state == "cancelling"

    fun snapshot(): Map<String, Any?> = linkedMapOf(
        "id" to id, "kind" to "transcribe", "state" to state, "percent" to percent, "message" to message,
        "error" to error, "source" to source, "text" to text, "outputs" to outputs,
        "started" to started, "finished" to finished, "result" to result,
    )
}

/**
 * Transcripts outlive the request, the screen and a restart of the HTTP server;
 * only the end of the process stops them.
 */
object AudioJobs {
    private const val KEPT = 20
    private val jobs = ConcurrentHashMap<String, AudioJob>()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** One recording at a time; the others wait. */
    val mutex = Mutex()

    operator fun get(id: String): AudioJob? = jobs[id]

    fun add(job: AudioJob) {
        jobs[job.id] = job
        jobs.values.filter { !it.active }.sortedByDescending { it.started }.drop(KEPT).forEach { jobs.remove(it.id) }
    }

    /** False when the job is unknown or already over. */
    fun cancel(id: String): Boolean {
        val job = jobs[id]?.takeIf { it.active } ?: return false
        job.cancel = true
        job.state = "cancelling"
        return true
    }
}
