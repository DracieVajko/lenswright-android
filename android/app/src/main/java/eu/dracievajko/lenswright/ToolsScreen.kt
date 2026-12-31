package eu.dracievajko.lenswright

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** A finished 3D model on the PC. */
data class ModelFile3d(val name: String, val url: String, val picture: String?) {
    val mime: String get() = if (name.endsWith(".stl", true)) "model/stl" else "model/gltf-binary"

    companion object {
        /** Null when the answer names no file on this PC. An older PC sends only `output`, always as GLB. */
        fun of(answer: JSONObject, pc: String, format: String): ModelFile3d? {
            val output = answer.optJSONObject("output")
            val path = answer.optJSONObject("artifact")?.optString("url")?.ifBlank { null }
                ?: output?.optString("path")?.ifBlank { null }?.let { "/v1/outputs/" + it.substringBeforeLast('.') + ".$format" }
                ?: return null
            val url = onPc(path, pc) ?: return null
            val name = ApiClient.headerSafe(path.substringAfterLast('/')).replace(':', '_').ifBlank { return null }
            return ModelFile3d(name, url, output?.optString("picture")?.let { onPc(it, pc) })
        }

        /** Only a path of the same server; the answer must not send the phone anywhere else. */
        private fun onPc(path: String, pc: String): String? =
            (pc + Uri.encode(path, "/%")).takeIf {
                path.startsWith("/v1/outputs/") && Uri.decode(path).split('/').none { part -> part == ".." }
            }
    }
}

/** Chat entry, file conversions, 3D models on the PC and the MiniCPM experiment. */
class ToolsScreen(app: MainActivity, root: View) : Screen(app, root) {
    private var operation = ""
    private var operationButton: View = id(R.id.btnToolsInfo)
    private var model: ModelFile3d? = null
    private val pick = app.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) convert(Picked.of(app, uri))
    }

    init {
        id<View>(R.id.btnLocalLlm).setOnClickListener { app.start(Intent(app, LocalLlmActivity::class.java)) }
        mapOf(R.id.btnToolsAudio to ("audio" to "audio/*"), R.id.btnToolsImage to ("image" to "image/*"),
            R.id.btnToolsExtract to ("extract" to "video/*"), R.id.btnToolsInfo to ("info" to "*/*"))
            .forEach { (button, what) ->
                id<View>(button).setOnClickListener {
                    operation = what.first
                    operationButton = it
                    app.launchPicker(pick, arrayOf(what.second))
                }
            }
        id<Spinner>(R.id.cadEngine).options(listOf(SpinnerItem("blender", "Blender"), SpinnerItem("sculta", "Sculta")))
        id<Spinner>(R.id.cadFormat).options(listOf("glb", "stl").map { SpinnerItem(it, it.uppercase()) })
        id<View>(R.id.btnCadGenerate).setOnClickListener { createModel(it) }
        id<View>(R.id.btnCadSave).setOnClickListener { model?.let { file -> saveModel(it, file) } }
        id<View>(R.id.btnLesRun).setOnClickListener { askExperiment(it) }
    }

    override fun onShown() {
        id<TextView>(R.id.lesStatus).setText(when {
            MiniCpmEngine.status(app)["available"] != true -> R.string.les_missing
            MiniCpmEngine.installedModels(app).isEmpty() -> R.string.les_no_model
            else -> R.string.les_ready
        })
    }

    override fun save(out: Bundle) = out.putString("tools_operation", operation)
    override fun restore(state: Bundle) { operation = state.getString("tools_operation").orEmpty() }

    private fun convert(file: Picked) {
        val result: TextView = id(R.id.toolsInfo)
        app.job(operationButton, result, R.string.working_file, needsServer = false) {
            val text = withContext(Dispatchers.IO) {
                val ext = file.name.substringAfterLast('.', "bin").filter { it.isLetterOrDigit() }.take(8)
                val copy = File(app.cacheDir, "tools-${System.nanoTime()}.$ext")
                try {
                    val read = app.contentResolver.openInputStream(file.uri)?.use { input ->
                        copy.outputStream().use { input.copyTo(it) }
                    }
                    if (read == null || read == 0L) return@withContext s(R.string.error_read_file)
                    when (operation) {
                        "audio" -> store(MediaTools.convertAudio(copy, "aac-192"))
                        "image" -> store(MediaTools.convertImage(copy, "jpg-95"))
                        "extract" -> store(MediaTools.extractAudio(copy))
                        else -> describe(JSONObject(MediaTools.info(copy)))
                    }
                } finally {
                    copy.delete()
                }
            }
            result.text = text
        }
    }

    private fun describe(info: JSONObject): String =
        info.keys().asSequence().filter { it != "path" }.joinToString("\n") { "$it: ${info.get(it)}" }

    private fun store(output: MediaTools.Output): String {
        val kind = output.mime.substringBefore('/').takeIf { it in setOf("audio", "video", "image") } ?: "text"
        val stored = OutputStore.store(app, kind, "." + output.name.substringAfterLast('.', "bin"), output.bytes,
            "tools", mapOf("engine" to "mediacodec", "file" to output.name))
        return s(R.string.done_file, stored["name"].toString(), Format.size(output.bytes.size.toLong()))
    }

    /** The PC builds the model; the phone only sends the description. */
    private fun createModel(button: View) {
        val prompt = id<EditText>(R.id.cadPrompt).text.toString().trim()
        val status: TextView = id(R.id.cadStatus)
        if (prompt.isEmpty()) return toast(R.string.enter_description)
        val pc = AppConfig.activeBaseUrl().ifBlank { return status.setText(R.string.cad_no_pc) }
        app.job(button, status, R.string.working_cad, needsServer = false) {
            val format = id<Spinner>(R.id.cadFormat).choice
            val body = JSONObject().put("prompt", prompt).put("format", format)
                .put("engine", id<Spinner>(R.id.cadEngine).choice)
                .put("request_id", "android-cad-" + System.currentTimeMillis())
            id<EditText>(R.id.cadSize).text.toString().toIntOrNull()?.takeIf { it > 0 }?.let { body.put("largest_mm", it) }
            id<View>(R.id.cadResult).isVisible = false
            model = null
            val reply = withContext(Dispatchers.IO) { ApiClient.post("$pc/v1/3d/generate", body) }
            val file = reply.takeIf { it.ok }?.json?.let { ModelFile3d.of(it, pc, format) }
            if (file == null) { status.text = app.failure(reply); return@job }
            model = file
            val picture = file.picture?.let { url ->
                withContext(Dispatchers.IO) { ApiClient.get(url, 30_000).takeIf { it.ok }?.bytes }
            }?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            id<ImageView>(R.id.cadImage).apply { setImageBitmap(picture); isVisible = picture != null }
            id<View>(R.id.cadResult).isVisible = true
            status.text = s(R.string.done_cad, file.name)
        }
    }

    private fun saveModel(button: View, file: ModelFile3d) {
        val status: TextView = id(R.id.cadStatus)
        app.job(button, status, R.string.working_file, needsServer = false) {
            val reply = withContext(Dispatchers.IO) { ApiClient.get(file.url, 120_000) }
            if (!reply.ok || reply.bytes.isEmpty()) { status.text = app.failure(reply); return@job }
            val saved = withContext(Dispatchers.IO) { Files.saveToDownloads(app, file.name, file.mime, reply.bytes) }
            status.setText(if (saved) R.string.saved_to_downloads else R.string.error_save)
        }
    }

    private fun askExperiment(button: View) {
        val prompt = id<EditText>(R.id.lesPrompt).text.toString().trim()
        if (prompt.isEmpty()) return toast(R.string.enter_text)
        val model = MiniCpmEngine.installedModels(app).firstOrNull()?.get("id") as? String ?: return toast(R.string.les_no_model)
        val slots = (id<EditText>(R.id.lesSlots).text.toString().toIntOrNull() ?: MiniCpmArgs.DEFAULT_SLOTS).coerceAtLeast(1)
        app.dialog(s(R.string.les_confirm_title)).setMessage(R.string.les_confirm)
            .setPositiveButton(R.string.les_run) { _, _ -> experiment(button, prompt, model, slots) }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun experiment(button: View, prompt: String, model: String, slots: Int) {
        val out: TextView = id(R.id.lesOutput)
        app.job(button, out, R.string.working_les, needsServer = false) {
            val result = withContext(Dispatchers.IO) {
                MiniCpmEngine.generate(ctx = app, modelDir = app.downloader.modelDir(model), prompt = prompt, maxTokens = 256, slots = slots)
            }
            out.text = if (!result.ok) s(R.string.error_with_reason, result.error.toString())
            else result.text + "\n\n" + s(R.string.meta_seconds, String.format(Locale.getDefault(), "%.1f", result.elapsedMs / 1000.0)) +
                (result.decodeTps?.let { String.format(Locale.getDefault(), " · %.2f tok/s", it) } ?: "")
        }
    }
}
