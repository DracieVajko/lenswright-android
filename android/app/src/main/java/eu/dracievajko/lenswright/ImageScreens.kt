package eu.dracievajko.lenswright

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Base64
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

object Images {
    fun decode(base64: String): Bitmap? = try {
        val bytes = Base64.decode(base64, Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (_: Exception) {
        null
    }

    /** The picture of an answer: one operation sends `image`, the OpenAI form sends `data`. */
    fun of(answer: JSONObject?): Bitmap? =
        (answer?.optString("image")?.ifEmpty { null }
            ?: answer?.optJSONArray("data")?.optJSONObject(0)?.optString("b64_json")?.ifEmpty { null })?.let { decode(it) }

    val EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "bmp", "heic", "heif")

    fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    /** Working size in the shape of the picture; a square would squeeze a photo. The engines need multiples of 64. */
    fun workSize(width: Int, height: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 512 to 512
        val scale = 512.0 / maxOf(width, height)
        fun side(value: Int) = (Math.round(value * scale / 64) * 64).toInt().coerceIn(256, 512)
        return side(width) to side(height)
    }

    /** Copy to Pictures/Lenswright, where the gallery finds it. */
    fun saveToGallery(app: MainActivity, bitmap: Bitmap, name: String = "lenswright_${System.currentTimeMillis()}"): Boolean = try {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Lenswright")
        }
        val uri = app.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        uri != null && app.contentResolver.openOutputStream(uri)?.use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        } == true
    } catch (e: Exception) {
        ConsoleLogger.log(ConsoleLogger.Level.ERROR, "gallery", "save failed: ${e.message}")
        false
    }
}

/** A "choose a picture" button with its label, and a folder button where it makes sense; the choice survives a restart of the screen. */
private class ImagePick(
    private val app: MainActivity, private val key: String,
    button: View, private val label: TextView, folder: View? = null,
) {
    var all: List<Picked> = emptyList()
        private set
    val picked: Picked? get() = all.firstOrNull()
    private var tree: Uri? = null
    private val launcher = app.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { tree = null; set(listOf(Picked.of(app, uri))) }
    }
    private val folderLauncher = if (folder == null) null
        else app.registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) openFolder(uri)
        }

    init {
        button.setOnClickListener { app.launchPicker(launcher, arrayOf("image/*")) }
        folder?.setOnClickListener { folderLauncher?.let { app.launchPicker(it, null) } }
    }

    private fun openFolder(uri: Uri) = app.lifecycleScope.launch {
        val found = withContext(Dispatchers.IO) { Files.inFolder(app, uri, Images.EXTENSIONS) }
        if (found.isEmpty()) return@launch app.toast(app.getString(R.string.pictures_folder_empty))
        tree = uri
        set(found)
    }

    private fun set(value: List<Picked>) {
        all = value.ifEmpty { return }
        label.text = value.singleOrNull()?.name ?: app.getString(R.string.pictures_chosen, value.size)
    }

    /** Of a folder only its address: Android ends an app that saves more than about 1 MB. */
    fun save(out: Bundle) = out.putStringArray(key,
        tree?.let { arrayOf(it.toString()) } ?: all.flatMap { listOf(it.uri.toString(), it.name) }.toTypedArray())

    fun restore(state: Bundle) {
        val saved = state.getStringArray(key).orEmpty()
        if (saved.size == 1) openFolder(Uri.parse(saved[0]))
        else set(saved.toList().chunked(2) { Picked(Uri.parse(it[0]), it[1]) })
    }

    /** Base64 of the file, or null after telling the user what is missing. */
    suspend fun load(): String? {
        val file = picked ?: return null.also { app.toast(app.getString(R.string.pick_image_first)) }
        return read(file) ?: null.also { app.toast(app.getString(R.string.error_read_file)) }
    }

    suspend fun read(file: Picked): String? {
        val bytes = withContext(Dispatchers.IO) { file.bytes(app) }
        return if (bytes == null || bytes.isEmpty()) null else withContext(Dispatchers.Default) { Images.encode(bytes) }
    }
}

/** Runs one operation on every chosen picture, with a Stop button that takes effect after the current one. */
private class ImageBatch(private val app: MainActivity, private val stop: View, private vararg val actions: View) {
    private var stopped = false
    private var busy = false
    /** Pictures of the last run that worked. */
    var done = 0
        private set

    init { stop.setOnClickListener { stopped = true; stop.isEnabled = false } }

    /** One operation at a time: two would share the Stop button and the status line. */
    fun job(button: View, status: TextView, working: Int, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        actions.forEach { it.isEnabled = false }
        app.job(button, status, working, block = block).invokeOnCompletion {
            app.runOnUiThread { busy = false; actions.forEach { it.isEnabled = true } }
        }
    }

    /** @param one the problem with the picture, or null when it worked. Returns the closing sentence. */
    suspend fun run(files: List<Picked>, status: TextView, one: suspend (Picked) -> String?): String {
        val problems = ArrayList<String>()
        done = 0
        stopped = false
        stop.isEnabled = true
        stop.isVisible = files.size > 1
        try {
            for ((index, file) in files.withIndex()) {
                if (stopped) break
                status.text = app.getString(R.string.transcribe_file_of, index + 1, files.size) + "\n" + file.name
                val problem = one(file)
                if (problem == null) done++ else problems += "${file.name}: $problem"
            }
        } finally {
            stop.isVisible = false
        }
        return (listOf(app.getString(R.string.pictures_done, done, files.size)) + problems).joinToString("\n")
    }
}

/** A result picture with its "save to gallery" button. */
private class ImageResult(private val app: MainActivity, private val card: View, private val image: ImageView, save: View) {
    private var bitmap: Bitmap? = null

    init {
        save.setOnClickListener {
            val shown = bitmap ?: return@setOnClickListener
            app.toast(app.getString(if (Images.saveToGallery(app, shown)) R.string.saved_to_gallery else R.string.error_save))
        }
    }

    fun show(value: Bitmap) {
        bitmap = value
        image.setImageBitmap(value)
        card.isVisible = true
        card.alpha = 0f
        card.animate().alpha(1f).setDuration(200).start()
    }
}

class UpscaleScreen(app: MainActivity, root: View) : Screen(app, root) {
    private val pick = ImagePick(app, "upscale_image", id(R.id.btnPickImage), id(R.id.imageFileLabel), id(R.id.btnPickFolder))
    private val batch = ImageBatch(app, id(R.id.btnUpscaleStop), id(R.id.btnUpscale), id(R.id.btnColorize))
    private val status: TextView = id(R.id.visionOut)
    private val result = ImageResult(app, id(R.id.upscaleResultCard), id(R.id.upscaleImage), id(R.id.btnSaveUpscale))

    init {
        id<View>(R.id.btnUpscale).setOnClickListener {
            withModel("upscale") { model ->
                run(it, "upscale", R.string.working_upscale, R.string.done_upscale) { put("scale", 2).putOpt("model", model) }
            }
        }
        id<View>(R.id.btnColorize).setOnClickListener {
            withModel("colorize") { model ->
                run(it, "colorize", R.string.working_colorize, R.string.done_colorize) { putOpt("model", model) }
            }
        }
    }

    private fun withModel(kind: String, then: (String?) -> Unit) {
        if (pick.picked == null) return toast(R.string.pick_image_first)
        app.chooseModel(app.downloader.allAssets().filter { it.kind == kind && app.downloader.isReady(it.id) }, then)
    }

    private fun run(button: View, path: String, working: Int, done: Int, extra: JSONObject.() -> Unit) {
        if (pick.picked == null) return toast(R.string.pick_image_first)
        val files = pick.all
        batch.job(button, status, working) {
            suspend fun send(file: Picked): Pair<Bitmap?, String> {
                val image = pick.read(file) ?: return null to s(R.string.error_read_file)
                val reply = withContext(Dispatchers.IO) {
                    ApiClient.post("${ApiClient.base()}/v1/images/$path", JSONObject().put("image", image).apply(extra))
                }
                val bitmap = withContext(Dispatchers.Default) { Images.of(reply.json) }
                return bitmap to if (bitmap == null) app.failure(reply) else ""
            }
            if (files.size == 1) {
                val (bitmap, problem) = send(files[0])
                if (bitmap == null) { status.text = problem; return@job }
                result.show(bitmap)
                status.text = s(done, bitmap.width, bitmap.height)
                return@job
            }
            // The result can be on the PC, and nobody saves a folder one by one: it goes to the gallery.
            val text = batch.run(files, status) { file ->
                val (bitmap, problem) = send(file)
                if (bitmap == null) return@run problem
                result.show(bitmap)
                val saved = withContext(Dispatchers.IO) {
                    Images.saveToGallery(app, bitmap, file.name.substringBeforeLast('.') + "_" + path)
                }
                if (saved) null else s(R.string.error_save)
            }
            status.text = if (batch.done > 0) text + "\n" + s(R.string.saved_to_gallery) else text
        }
    }

    override fun save(out: Bundle) = pick.save(out)
    override fun restore(state: Bundle) = pick.restore(state)
}

/** Asks only when several models are installed; null lets the server decide. */
fun MainActivity.chooseModel(installed: List<ModelAsset>, then: (String?) -> Unit) {
    if (installed.size < 2 || AppConfig.connectionMode == "remote") return then(installed.singleOrNull()?.id)
    dialog(getString(R.string.model_choose))
        .setItems(installed.map { it.title }.toTypedArray()) { _, which -> then(installed[which].id) }
        .setNegativeButton(R.string.action_cancel, null).show()
}

/** OCR and picture descriptions. */
class ReadImageScreen(app: MainActivity, root: View) : Screen(app, root) {
    private val pick = ImagePick(app, "caption_image", id(R.id.btnPickImageCaption), id(R.id.captionImageLabel), id(R.id.btnPickFolderCaption))
    private val batch = ImageBatch(app, id(R.id.btnCaptionStop), id(R.id.btnCaption), id(R.id.btnOcr))
    private val caption: TextView = id(R.id.captionOut)
    private val ocr: TextView = id(R.id.ocrOut)

    init {
        id<View>(R.id.btnCaption).setOnClickListener { button ->
            if (pick.picked == null) return@setOnClickListener toast(R.string.pick_image_first)
            app.chooseModel(app.downloader.allAssets().filter {
                it.kind in setOf("vlm", "les") && app.downloader.isReady(it.id) &&
                    MiniCpmEngine.findModelFiles(app.downloader.modelDir(it.id)) != null
            }) { describe(button, it) }
        }
        id<View>(R.id.btnOcr).setOnClickListener { chooseModel(it) }
    }

    private fun describe(button: View, model: String?) {
        val question = id<EditText>(R.id.captionQuestion).text.toString().trim()
        read(button, caption, R.string.working_caption, "caption") {
            putOpt("model", model)
            if (question.isNotEmpty()) put("prompt", question)
        }
    }

    /** Send every chosen picture and show the texts, a long one shortened. */
    private fun read(button: View, out: TextView, working: Int, path: String, extra: JSONObject.() -> Unit) {
        val files = pick.all
        batch.job(button, out, working) {
            /** Text and problem; exactly one of them is filled. */
            suspend fun send(file: Picked): Pair<String, String> {
                val image = pick.read(file) ?: return "" to s(R.string.error_read_file)
                val reply = withContext(Dispatchers.IO) {
                    ApiClient.post("${ApiClient.base()}/v1/images/$path", JSONObject().put("image", image).apply(extra))
                }
                val text = reply.json?.let { it.optString("caption").ifEmpty { it.optString("text") } }.orEmpty()
                return when {
                    !reply.ok -> "" to app.failure(reply)
                    text.isBlank() -> "" to s(if (path == "ocr") R.string.ocr_nothing else R.string.error_empty_answer)
                    text.length > 4000 -> text.take(4000) + "\n\n" + s(R.string.text_shortened) to ""
                    else -> text to ""
                }
            }
            if (files.size == 1) {
                val (text, problem) = send(files[0])
                out.text = text.ifEmpty { problem }
                return@job
            }
            val texts = ArrayList<String>()
            val end = batch.run(files, out) { file ->
                val (text, problem) = send(file)
                if (text.isNotEmpty()) texts += "${file.name}\n$text"
                problem.ifEmpty { null }
            }
            // The text on the screen is saved with it, and Android allows only about 1 MB.
            val all = texts.joinToString("\n\n")
            out.text = (if (all.length > 60_000) all.take(60_000) + "\n\n" + s(R.string.text_shortened) else all) + "\n\n" + end
        }
    }

    private fun chooseModel(button: View) {
        if (pick.picked == null) return toast(R.string.pick_image_first)
        val installed = app.downloader.allAssets().filter { it.kind == "ocr" && app.downloader.isReady(it.id) }
        when (installed.size) {
            // A connected PC has models of its own and picks its default.
            0 -> if (AppConfig.connectionMode != "local" && AppConfig.activeBaseUrl().isNotBlank()) read(button, null)
            else app.dialog(s(R.string.ocr_no_model_title)).setMessage(R.string.ocr_no_model)
                .setPositiveButton(R.string.home_choose_model) { _, _ -> app.openModels() }
                .setNegativeButton(R.string.action_cancel, null).show()
            1 -> read(button, installed[0].id)
            else -> app.dialog(s(R.string.ocr_choose_model))
                .setItems(installed.map { it.title }.toTypedArray()) { _, which -> read(button, installed[which].id) }
                .setNegativeButton(R.string.action_cancel, null).show()
        }
    }

    private fun read(button: View, model: String?) =
        read(button, ocr, R.string.working_ocr, "ocr") { put("language", "auto").putOpt("model", model) }

    override fun save(out: Bundle) = pick.save(out)
    override fun restore(state: Bundle) = pick.restore(state)
}

/** Repaint, recolour or extend a picture. */
class EditImageScreen(app: MainActivity, root: View) : Screen(app, root) {
    private val image = ImagePick(app, "edit_image", id(R.id.btnPickInpaint), id(R.id.inpaintFileLabel))
    private val mask = ImagePick(app, "edit_mask", id(R.id.btnPickMask), id(R.id.maskFileLabel))
    private val mode: Spinner = id(R.id.spinnerPaintMode)
    private val prompt: EditText = id(R.id.paintPrompt)
    private val color: EditText = id(R.id.paintColor)
    private val strength: SeekBar = id(R.id.paintStrength)
    private val status: TextView = id(R.id.paintStatus)
    private val result = ImageResult(app, id(R.id.paintResultCard), id(R.id.paintImage), id(R.id.btnSaveInpaint))

    init {
        showModes()
        mode.onChoice { chosen ->
            // Show only what the chosen edit uses.
            fun show(on: Boolean, vararg views: Int) = views.forEach { id<View>(it).isVisible = on }
            show(chosen == "color", R.id.paintColorLayout)
            show(chosen in MASKED, R.id.btnPickMask, R.id.maskFileLabel)
            show(chosen in MASKED || chosen == "edits", R.id.paintStrength, R.id.paintStrengthLabel)
            show(chosen != "restore", R.id.paintPromptLayout)
            show(chosen in MASKED || chosen == "outpaint", R.id.paintNegativeLayout, R.id.paintGuidanceLayout)
        }
        id<View>(R.id.btnInpaint).setOnClickListener { run(it) }
    }

    /** Repairing a photo needs a large model that only the PC has. */
    private fun showModes() {
        val pc = AppConfig.connectionMode != "local" && AppConfig.activeBaseUrl().isNotBlank()
        mode.options(listOfNotNull(
            SpinnerItem("add", s(R.string.paint_add)), SpinnerItem("remove", s(R.string.paint_remove)),
            SpinnerItem("color", s(R.string.paint_recolor)), SpinnerItem("outpaint", s(R.string.paint_extend)),
            SpinnerItem("edits", s(R.string.paint_whole)),
            SpinnerItem("restore", s(R.string.paint_restore)).takeIf { pc }))
    }

    override fun onShown() = showModes()

    private fun run(button: View) {
        val chosen = mode.choice
        val text = prompt.text.toString().trim()
        val hex = color.text.toString().trim()
        val source = image.picked
        when {
            source == null -> return toast(R.string.pick_image_first)
            chosen in MASKED && mask.picked == null -> return toast(R.string.pick_mask_first)
            chosen == "color" && !hex.matches(Regex("#[0-9A-Fa-f]{6}")) -> return toast(R.string.error_color)
            chosen in setOf("add", "outpaint", "edits") && text.isEmpty() -> return toast(R.string.enter_description)
        }
        app.job(button, status, R.string.working_edit) {
            val change = strength.progress / 100.0
            val (width, height) = withContext(Dispatchers.IO) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                runCatching { app.contentResolver.openInputStream(source!!.uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } }
                Images.workSize(bounds.outWidth, bounds.outHeight)
            }
            val reply = if (chosen == "edits") withContext(Dispatchers.IO) {
                ApiClient.upload("${ApiClient.base()}/v1/images/edits", mapOf("prompt" to text, "strength" to "$change", "size" to "${width}x$height"),
                    source!!.name, "image/*", field = "image") { app.contentResolver.openInputStream(source.uri) }
            } else {
                val body = JSONObject().put("image", image.load() ?: run { status.text = ""; return@job })
                if (chosen == "restore") body.put("width", width).put("height", height)
                else body.put("prompt", text)
                    .put("negative_prompt", id<EditText>(R.id.paintNegative).text.toString().trim())
                    .put("guidance", (id<EditText>(R.id.paintGuidance).text.toString().toDoubleOrNull() ?: 1.0).coerceIn(1.0, 20.0))
                if (chosen == "outpaint") body.put("margin", 0.25).put("steps", 6)
                if (chosen in MASKED) body.put("mask", mask.load() ?: run { status.text = ""; return@job })
                    .put("strength", change).put("mode", chosen).put("color", hex)
                    .put("width", 512).put("height", 512)
                val path = if (chosen in MASKED) "inpaint" else chosen
                withContext(Dispatchers.IO) { ApiClient.post("${ApiClient.base()}/v1/images/$path", body) }
            }
            val bitmap = Images.of(reply.json)
            if (bitmap == null) { status.text = app.failure(reply); return@job }
            result.show(bitmap)
            status.text = s(R.string.done_edit, bitmap.width, bitmap.height)
        }
    }

    override fun save(out: Bundle) { image.save(out); mask.save(out) }
    override fun restore(state: Bundle) { image.restore(state); mask.restore(state) }

    private companion object { val MASKED = setOf("add", "remove", "color") }
}
