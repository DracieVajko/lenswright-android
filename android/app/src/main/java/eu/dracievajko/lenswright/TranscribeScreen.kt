package eu.dracievajko.lenswright

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.view.View
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Recordings and live speech to text. */
class TranscribeScreen(app: MainActivity, root: View) : Screen(app, root) {
    private val fileLabel: TextView = id(R.id.audioFileLabel)
    private val record: MaterialButton = id(R.id.btnRecordAudio)
    private val quality: Spinner = id(R.id.spinnerQuality)
    private val model: Spinner = id(R.id.spinnerModel)
    private val language: Spinner = id(R.id.spinnerLang)
    private val format: Spinner = id(R.id.spinnerOutput)
    private val deleteSource: MaterialSwitch = id(R.id.switchDeleteSource)
    private val postprocess: MaterialSwitch = id(R.id.switchGemma)
    private val postprocessMode: Spinner = id(R.id.spinnerGemmaMode)
    private val status: TextView = id(R.id.transcribeStatus)
    private val out: EditText = id(R.id.transcribeOut)
    private var audio: List<Picked> = emptyList()
    private val stop: MaterialButton = id(R.id.btnTranscribeStop)
    @Volatile private var stopped = false
    private var following = false
    private var title = ""
    private var recorder: MediaRecorder? = null
    private var recording: File? = null

    private val liveMic: MaterialSwitch = id(R.id.switchLiveMic)
    private val liveDevice: MaterialSwitch = id(R.id.switchLiveDevice)
    private val liveModel: Spinner = id(R.id.spinnerLiveModel)
    private val liveLanguage: Spinner = id(R.id.spinnerLiveLang)
    private val liveStatus: TextView = id(R.id.liveStatus)
    private val liveStart: MaterialButton = id(R.id.btnLiveStart)
    private val liveStop: MaterialButton = id(R.id.btnLiveStop)
    private var livePoll: Job? = null

    private val pick = app.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) setAudio(uris.map { Picked.of(app, it) })
    }
    private val pickFolder = app.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) app.lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) { runCatching { recordings(DocumentFile.fromTreeUri(app, uri)) }.getOrDefault(emptyList()) }
            if (found.isEmpty()) toast(R.string.transcribe_folder_empty) else setAudio(found)
        }
    }
    private var afterMicrophone: () -> Unit = {}
    private val microphone = app.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) afterMicrophone() else toast(R.string.microphone_denied)
    }
    private val screenAudio = app.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) startLive(result.data)
        else toast(R.string.capture_denied)
    }

    init {
        val codes = listOf("sk", "cs", "en", "de", "fr", "es", "it", "pl", "ru", "uk", "hu", "auto")
        language.options(Format.languages(app, codes), Appearance.speechLanguage(app))
        liveLanguage.options(Format.languages(app, codes), Appearance.speechLanguage(app))
        quality.options(listOf(SpinnerItem("spare", s(R.string.quality_low)),
            SpinnerItem("standard", s(R.string.quality_standard)), SpinnerItem("high", s(R.string.quality_high))), "standard")
        format.options(listOf(
            SpinnerItem("both", s(R.string.format_both)), SpinnerItem("txt", s(R.string.format_txt)),
            SpinnerItem("md", s(R.string.format_md)), SpinnerItem("srt", s(R.string.format_srt)),
            SpinnerItem("vtt", s(R.string.format_vtt)), SpinnerItem("json", s(R.string.format_json)),
            SpinnerItem("verbose_json", s(R.string.format_verbose_json))))
        postprocessMode.options(listOf(
            SpinnerItem("cleanup", s(R.string.edit_cleanup)), SpinnerItem("translate", s(R.string.edit_translate)),
            SpinnerItem("summarize", s(R.string.edit_summarize)), SpinnerItem("rewrite", s(R.string.edit_rewrite))))
        postprocess.setOnCheckedChangeListener { _, on -> postprocessMode.isVisible = on }

        id<View>(R.id.btnPickAudio).setOnClickListener { app.launchPicker(pick, arrayOf("audio/*", "video/*")) }
        record.setOnClickListener { if (recorder == null) withMicrophone { startRecording() } else stopRecording() }
        model.onChoice { warnAboutLanguage() }
        language.onChoice { warnAboutLanguage() }
        id<View>(R.id.btnPickAudioFolder).setOnClickListener { app.launchPicker(pickFolder, null) }
        id<View>(R.id.btnTranscribe).setOnClickListener { transcribe(it) }
        stop.setOnClickListener { stopTranscript() }
        id<View>(R.id.btnClearTranscript).setOnClickListener { out.setText(""); title = ""; status.text = "" }
        id<View>(R.id.btnCopyTranscript).setOnClickListener {
            if (out.text.isBlank()) toast(R.string.nothing_to_copy)
            else { app.copyText("Lenswright", out.text.toString()); toast(R.string.copied) }
        }
        id<View>(R.id.btnSaveTranscript).setOnClickListener {
            toast(if (saveText(out.text.toString())) R.string.saved_to_downloads else R.string.error_save)
        }
        // The text is editable, so the buttons follow what is really in the field.
        out.doAfterTextChanged { id<View>(R.id.btnSaveTranscript).isVisible = !it.isNullOrBlank() }

        liveStart.setOnClickListener { askLive() }
        liveStop.setOnClickListener { stopLive() }
        id<View>(R.id.btnLiveOutputs).setOnClickListener { app.openOutputs() }
        renderLive()
    }

    override fun onShown() {
        val online = LlmClient.isConfigured()
        postprocess.isEnabled = online
        if (!online) postprocess.isChecked = false
        id<TextView>(R.id.postprocessHint).setText(if (online) R.string.postprocess_ready else R.string.postprocess_off)
        renderLive()
        resume()
        app.lifecycleScope.launch {
            val local = (app.downloader.allAssets() + app.downloader.orphanAssets()).filter { it.kind == "audio" }
            val mode = AppConfig.connectionMode
            val pc = if (mode == "local" || AppConfig.activeBaseUrl().isBlank()) emptyList()
            else runCatching { PcModelClient.listModels().filter { it.kind == "audio" } }.getOrDefault(emptyList())
            val found = ModelPicker.build(local, pc, mode, { app.downloader.isReady(it) }, model.choice)
            val none = listOf(SpinnerItem("", s(R.string.label_no_installed_model)))
            model.options(found.choices.map { SpinnerItem(it.id, it.label) }.ifEmpty { none })
            // Live capture always runs in the phone; Qwen3-ASR cannot work on a stream.
            liveModel.options(local.filter { app.downloader.isReady(it.id) && !it.id.startsWith("qwen3-asr") }
                .map { SpinnerItem(it.id, it.title) }.ifEmpty { none })
        }
    }

    private fun setAudio(values: List<Picked>) {
        if (values.isEmpty()) return
        audio = values
        fileLabel.text = if (values.size == 1) values[0].name
            else s(R.string.transcribe_chosen, values.size) + "\n" + values.joinToString("\n") { it.name }
    }

    /** Say it before an hour of work, not after it. */
    private fun warnAboutLanguage() {
        if (following) return
        val warning = s(R.string.transcribe_language_unknown)
        if (!SpeechLanguages.knows(model.choice, language.choice)) status.text = warning
        else if (status.text.toString() == warning) status.text = ""
    }

    /** Recordings in a folder and its subfolders, by name. */
    private fun recordings(folder: DocumentFile?, depth: Int = 0): List<Picked> =
        folder?.listFiles().orEmpty().sortedBy { it.name.orEmpty().lowercase() }.flatMap { entry ->
            val name = entry.name.orEmpty()
            when {
                name.startsWith(".") -> emptyList()
                entry.isDirectory -> if (depth < 8) recordings(entry, depth + 1) else emptyList()
                name.substringAfterLast('.', "").lowercase() in ApiServer.ALLOWED_AUDIO_EXT -> listOf(Picked(entry.uri, name))
                else -> emptyList()
            }
        }

    override fun save(out: Bundle) {
        out.putStringArray("audio_files", audio.flatMap { listOf(it.uri.toString(), it.name) }.toTypedArray())
        out.putString("transcript_title", title)
    }

    override fun restore(state: Bundle) {
        setAudio(state.getStringArray("audio_files").orEmpty().toList().chunked(2) { Picked(Uri.parse(it[0]), it[1]) })
        title = state.getString("transcript_title").orEmpty()
    }

    // ---------------------------------------------------------- recording

    private fun withMicrophone(then: () -> Unit) {
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return then()
        afterMicrophone = then
        microphone.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun startRecording() {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        // In Files, so a recording is not lost when its transcript fails.
        val file = File(OutputStore.kindDir(app, "audio"), "recording-$stamp.m4a")
        // A phone that refuses the chosen quality still records in the standard one.
        for (preset in listOf(quality.choice, "standard").distinct()) {
            val (bits, rate) = RecordingQuality.preset(preset)
            @Suppress("DEPRECATION")
            val next = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(app) else MediaRecorder()
            try {
                next.setAudioSource(MediaRecorder.AudioSource.MIC)
                next.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                next.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                next.setAudioEncodingBitRate(bits)
                next.setAudioSamplingRate(rate)
                next.setOutputFile(file.absolutePath)
                next.prepare()
                next.start()
                recorder = next
                recording = file
                record.setText(R.string.btn_record_stop)
                fileLabel.setText(R.string.recording_now)
                return
            } catch (e: Exception) {
                next.release()
                ConsoleLogger.log(ConsoleLogger.Level.WARN, "recording", "$preset failed: ${e.message}")
            }
        }
        file.delete()
        toast(R.string.error_recording)
    }

    private fun stopRecording() {
        val active = recorder ?: return
        val file = recording
        recorder = null
        recording = null
        // stop() throws when nothing was captured; the recorder must be released anyway.
        val captured = runCatching { active.stop() }.isSuccess
        active.release()
        record.setText(R.string.btn_record)
        if (captured && file != null && file.length() > 0) setAudio(listOf(Picked(Uri.fromFile(file), file.name)))
        else {
            file?.delete()
            fileLabel.setText(R.string.recording_empty)
        }
    }

    /** Android mutes the microphone of an app in the background: keep what was recorded so far. */
    override fun onStop() = stopRecording()

    // --------------------------------------------------------- transcript

    private fun transcribe(button: View) {
        stopRecording()
        val sources = audio.ifEmpty { return toast(R.string.pick_audio_first) }
        val chosen = model.choice.ifEmpty { return toast(R.string.hint_no_installed_model) }
        if (following) return
        val wanted = format.choice
        stopped = false
        following = true
        stop.isVisible = true
        app.job(button, status, R.string.working_transcribe) {
            val texts = ArrayList<String>()
            val notes = ArrayList<String>()
            for ((index, source) in sources.withIndex()) {
                if (stopped) break
                val place = if (sources.size == 1) "" else s(R.string.transcribe_file_of, index + 1, sources.size) + "\n"
                status.text = place + s(R.string.transcribe_progress, source.name, 0)
                val fields = mapOf(
                    "model" to chosen, "language" to language.choice, "output_format" to wanted,
                    "response_format" to if (wanted == "both") "json" else wanted,
                    "delete_source" to deleteSource.isChecked.toString(), "background" to "true")
                val base = ApiClient.base()
                val reply = withContext(Dispatchers.IO) {
                    ApiClient.upload("$base/v1/audio/transcriptions", fields, source.name, "application/octet-stream") {
                        app.contentResolver.openInputStream(source.uri)
                    }
                }
                val id = reply.json?.optString("id").orEmpty()
                // A PC with an older version answers with the finished transcript.
                val done = when {
                    !reply.ok -> Done(problem = app.failure(reply))
                    reply.code != 202 || id.isEmpty() ->
                        Done(reply.json?.optString("text") ?: reply.text, reply.json?.optJSONArray("outputs"))
                    else -> {
                        remember(base, id)
                        follow(base, id, source.name, place) { part -> show(sources, texts + part) }
                    }
                }
                if (done.text.isNotBlank()) texts += titled(sources, source.name, done.text)
                show(sources, texts)
                if (done.problem.isNotEmpty()) notes += if (sources.size == 1) done.problem else "${source.name}: ${done.problem}"
                else if (done.text.isBlank()) notes += "${source.name}: ${s(R.string.transcript_empty)}"
                else if (deleteSource.isChecked) notes += s(if (removeSource(source, done.outputs)) R.string.source_deleted else R.string.source_kept)
            }
            title = ""
            if (texts.isNotEmpty() && notes.isEmpty() || deleteSource.isChecked && texts.size == sources.size) notes.add(0, s(R.string.done_transcribe))
            if (texts.isNotEmpty() && postprocess.isChecked && !stopped) notes += improve(out.text.toString())
            status.text = notes.distinct().joinToString("\n")
        }.invokeOnCompletion { app.runOnUiThread { following = false; stop.isVisible = false; stop.isEnabled = true } }
    }

    private class Done(val text: String = "", val outputs: JSONArray? = null, val problem: String = "")

    private fun titled(sources: List<Picked>, name: String, text: String) = if (sources.size == 1) text else "$name\n\n$text"
    private fun show(sources: List<Picked>, texts: List<String>) {
        if (texts.isNotEmpty()) out.setText(texts.joinToString(if (sources.size == 1) "" else "\n\n"))
    }

    /**
     * Ask for the state until the transcript is over. There is no time limit: a
     * large model may need an hour, and one long request used to give up after
     * twenty minutes although the phone was still working.
     */
    private suspend fun follow(base: String, id: String, name: String, place: String, part: (String) -> Unit): Done {
        var silent = 0
        var shown = ""
        while (true) {
            val reply = withContext(Dispatchers.IO) { ApiClient.get("$base/v1/jobs/$id", 15_000, quiet = true) }
            val job = reply.json
            if (!reply.ok || job == null) {
                if (reply.code == 404 || ++silent > 40) {
                    forget()
                    return Done(problem = if (reply.code == 404) s(R.string.transcribe_interrupted) else app.failure(reply))
                }
                delay(3000)
                continue
            }
            silent = 0
            val text = job.optString("text")
            when (job.optString("state")) {
                "done" -> { forget(); return Done(text, job.optJSONArray("outputs")) }
                "error" -> { forget(); return Done(text, problem = s(R.string.transcribe_failed, job.optString("error"))) }
                "cancelled" -> { forget(); return Done(text, problem = s(R.string.transcribe_stopped)) }
                "interrupted" -> { forget(); return Done(text, problem = s(R.string.transcribe_interrupted)) }
            }
            status.text = place + if (job.optString("state") == "queued") s(R.string.transcribe_waiting)
                else s(R.string.transcribe_progress, name, job.optInt("percent"))
            if (text.isNotBlank() && text != shown) { shown = text; part(text) }
            delay(1500)
        }
    }

    /** The transcript goes on when this screen is destroyed; find it again when the screen returns. */
    private fun remember(base: String, id: String) =
        AppConfig.prefs(app).edit().putString(KEY_JOB, id).putString(KEY_JOB_BASE, base).apply()

    private fun forget() = AppConfig.prefs(app).edit().remove(KEY_JOB).remove(KEY_JOB_BASE).apply()

    private fun resume() {
        val id = AppConfig.prefs(app).getString(KEY_JOB, null) ?: return
        val base = AppConfig.prefs(app).getString(KEY_JOB_BASE, null) ?: ApiClient.PHONE
        if (following) return
        following = true
        stop.isVisible = true
        app.job(id(R.id.btnTranscribe), status, R.string.working_transcribe) {
            val name = withContext(Dispatchers.IO) { ApiClient.get("$base/v1/jobs/$id", 15_000, quiet = true) }.json?.optString("source").orEmpty()
            val done = follow(base, id, name, "") { out.setText(it) }
            if (done.text.isNotBlank()) out.setText(done.text)
            status.text = done.problem.ifEmpty { s(if (done.text.isBlank()) R.string.transcript_empty else R.string.done_transcribe) }
        }.invokeOnCompletion { app.runOnUiThread { following = false; stop.isVisible = false; stop.isEnabled = true } }
    }

    private fun stopTranscript() {
        stopped = true
        stop.isEnabled = false
        val id = AppConfig.prefs(app).getString(KEY_JOB, null) ?: return
        val base = AppConfig.prefs(app).getString(KEY_JOB_BASE, null) ?: ApiClient.PHONE
        app.lifecycleScope.launch(Dispatchers.IO) { ApiClient.post("$base/v1/jobs/$id/cancel", JSONObject(), 15_000) }
    }

    /** Send the text to the configured provider in parts; a part that fails keeps its original text. */
    private suspend fun improve(text: String): String {
        status.setText(R.string.working_postprocess)
        val task = when (postprocessMode.choice) {
            "translate" -> "Translate the following text to ${Locale(language.choice).getDisplayLanguage(Locale.ENGLISH)}. Return only the translation:"
            "summarize" -> "Summarize the following text in a few sentences. Return only the summary:"
            "rewrite" -> "Rewrite the following text to be clearer and more readable. Return only the rewritten text:"
            else -> "Fix spelling, grammar, and punctuation in this transcription. Keep the original language. Return only the corrected text:"
        }
        val parts = LlmClient.split(text)
        val done = withContext(Dispatchers.IO) { parts.map { LlmClient.complete("$task\n\n$it") } }
        val failed = done.count { it == null }
        if (failed == parts.size) return s(R.string.postprocess_failed)
        val result = parts.indices.joinToString("\n\n") { done[it] ?: parts[it] }
        out.setText(result)
        title = withContext(Dispatchers.IO) {
            LlmClient.complete("Generate a short (max 6 words) title for this text. Return only the title, no quotes:\n\n${result.take(2000)}", maxTokens = 32)
        }.orEmpty().trim().trim('"').take(60)
        return if (failed == 0) s(R.string.postprocess_done) else s(R.string.postprocess_partial, failed, parts.size)
    }

    /** Delete the recording only when the server confirmed that the transcript is stored. */
    private fun removeSource(source: Picked, stored: JSONArray?): Boolean {
        val paths = (0 until (stored?.length() ?: 0)).map { stored?.optJSONObject(it)?.optString("path").orEmpty() }
        if (!DeleteSourceGuard.shouldDelete(true, paths, "done")) return false
        val removed = runCatching {
            when {
                source.uri.scheme == "file" -> OutputStore.delete(File(source.uri.path.orEmpty()))
                DocumentsContract.isDocumentUri(app, source.uri) -> DocumentsContract.deleteDocument(app.contentResolver, source.uri)
                else -> app.contentResolver.delete(source.uri, null, null) > 0
            }
        }.getOrDefault(false)
        if (removed) {
            audio = audio - source
            if (audio.isEmpty()) fileLabel.text = "" else setAudio(audio)
        }
        return removed
    }

    private fun saveText(text: String): Boolean = try {
        val base = title.replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim().replace(' ', '_')
            .ifEmpty { "lenswright_${System.currentTimeMillis()}" }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "$base.md")
            put(MediaStore.Downloads.MIME_TYPE, "text/markdown")
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/Lenswright")
        }
        val uri = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        uri != null && app.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) } != null
    } catch (e: Exception) {
        ConsoleLogger.log(ConsoleLogger.Level.ERROR, "transcribe", "save failed: ${e.message}")
        false
    }

    // --------------------------------------------------------------- live

    private fun askLive() {
        if (!liveMic.isChecked && !liveDevice.isChecked) return toast(R.string.live_choose_source)
        if (liveModel.choice.isEmpty()) return toast(R.string.hint_no_installed_model)
        // Android requires the microphone permission for captured playback too.
        withMicrophone {
            if (liveDevice.isChecked) {
                val manager = app.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                app.launchPicker(screenAudio, manager.createScreenCaptureIntent())
            } else startLive(null)
        }
    }

    private fun startLive(projection: Intent?) {
        app.job(liveStart, liveStatus, R.string.working_live, phone = true) {
            val chosen = liveModel.choice
            val spoken = liveLanguage.choice.ifEmpty { "auto" }
            val sources = listOfNotNull("mic".takeIf { liveMic.isChecked }, "device".takeIf { projection != null })
            if (!DiffusionService.promoteForLive("mic" in sources, projection != null)) {
                liveStatus.setText(R.string.live_refused)
                return@job
            }
            val error = withContext(Dispatchers.IO) {
                LiveCapture.attach(app)
                val reply = ApiClient.post("${ApiClient.PHONE}/v1/live/sessions",
                    JSONObject().put("language", spoken).put("model", chosen), 15_000)
                val session = reply.json?.optString("id").orEmpty()
                if (session.isBlank()) app.failure(reply)
                else { LiveCapture.start(app, session, sources, chosen, spoken, projection); null }
            }
            if (error != null) liveStatus.text = error
        }.invokeOnCompletion { app.runOnUiThread { renderLive() } }
    }

    private fun stopLive() {
        liveStop.isEnabled = false
        app.lifecycleScope.launch {
            withContext(Dispatchers.IO) { LiveCapture.stop() }
            renderLive()
        }
    }

    private fun renderLive() {
        val state = LiveCapture.status()
        val running = state["running"] == true
        liveStart.isEnabled = !running
        liveStop.isEnabled = running
        if (running) {
            val skipped = (state["source_reasons"] as? Map<*, *>).orEmpty().entries.joinToString("; ") { "${it.key}: ${it.value}" }
            liveStatus.text = if (skipped.isEmpty()) s(R.string.live_running) else s(R.string.live_running_skipped, skipped)
        } else if (livePoll != null) liveStatus.setText(R.string.live_stopped)
        if (!running) { livePoll?.cancel(); livePoll = null; return }
        if (livePoll?.isActive == true) return
        livePoll = app.lifecycleScope.launch {
            while (LiveCapture.status()["running"] == true) {
                val session = LiveCapture.status()["session_id"]?.toString().orEmpty()
                val (mic, device) = withContext(Dispatchers.IO) {
                    val sources = ApiClient.get("${ApiClient.PHONE}/v1/live/sessions/$session", quiet = true).json?.optJSONObject("descriptors")
                    lastLine(sources?.optJSONObject("mic")?.optString("url")) to lastLine(sources?.optJSONObject("device")?.optString("url"))
                }
                id<TextView>(R.id.liveTailMic).text = mic
                id<TextView>(R.id.liveTailDevice).text = device
                delay(1000)
            }
            renderLive()
        }
    }

    private fun lastLine(path: String?): String =
        if (path.isNullOrBlank()) "" else ApiClient.get(ApiClient.PHONE + path, quiet = true)
            .takeIf { it.ok }?.text?.lines()?.lastOrNull { it.isNotBlank() }.orEmpty()

    override fun onDestroy() = stopRecording()

    private companion object {
        const val KEY_JOB = "transcript_job"
        const val KEY_JOB_BASE = "transcript_job_base"
    }
}
