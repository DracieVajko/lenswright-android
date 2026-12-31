package eu.dracievajko.lenswright

import android.media.MediaPlayer
import android.view.View
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** Text to speech and voice cloning. */
class VoiceScreen(app: MainActivity, root: View) : Screen(app, root) {
    private val text: EditText = id(R.id.voiceText)
    private val voice: Spinner = id(R.id.spinnerVoice)
    private val language: Spinner = id(R.id.spinnerVoiceLang)
    private val tone: Spinner = id(R.id.spinnerEmotion)
    private val status: TextView = id(R.id.voiceStatus)
    private val cloneStatus: TextView = id(R.id.cloneStatus)
    private var player: MediaPlayer? = null
    private var pcFirst = false
    private var voices: Map<String, Voice> = emptyMap()

    /** @param id the name that its server knows */
    data class Voice(val id: String, val label: String, val source: String, val onPc: Boolean)

    private val pick = app.registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) askConsent(Picked.of(app, uri))
    }

    init {
        voice.options(listOf(SpinnerItem(SYSTEM, s(R.string.voice_system))))
        language.options(Format.languages(app, listOf("sk", "en", "cs", "de", "pl", "hu", "uk", "es", "fr", "it")), Appearance.speechLanguage(app))
        // Only tones that change the speech are offered.
        tone.options(VoiceProfiles.emotions.filter { it.applies != "unsupported" }.map { SpinnerItem(it.id, toneName(it.id)) })
        id<View>(R.id.btnVoiceGenerate).setOnClickListener { speak(it) }
        id<View>(R.id.btnCloneVoice).setOnClickListener { app.launchPicker(pick, arrayOf("audio/*")) }
    }

    private fun toneName(id: String) = s(when (id) {
        "warm" -> R.string.tone_warm
        "cheerful" -> R.string.tone_cheerful
        "calm" -> R.string.tone_calm
        "serious" -> R.string.tone_serious
        "sad" -> R.string.tone_sad
        "angry" -> R.string.tone_angry
        else -> R.string.tone_neutral
    })

    override fun onShown() {
        app.lifecycleScope.launch {
            val pcUrl = AppConfig.activeBaseUrl().takeIf { AppConfig.connectionMode != "local" && it.isNotBlank() }
            val (phone, pc) = withContext(Dispatchers.IO) {
                ApiClient.get(ApiClient.onPhone("/v1/audio/voices"), quiet = true) to
                    pcUrl?.let { ApiClient.get("$it/v1/audio/voices", quiet = true) }
            }
            val onPhone = parse(phone.takeIf { it.ok }?.json, onPc = false).associateBy { it.id }
            val onPc = parse(pc?.takeIf { it.ok }?.json, onPc = true).associateBy { "pc:${it.id}" }
            // Without an answer the list keeps what it had; the system voice is always there.
            if (!phone.ok && pc?.ok != true) return@launch
            voices = onPhone + onPc
            val mine = listOf(SpinnerItem(SYSTEM, s(R.string.voice_system))) + onPhone.map { (key, voice) ->
                SpinnerItem(key, if (voice.source == "cloned") s(R.string.voice_cloned, voice.label) else voice.label)
            }
            val remote = onPc.map { (key, voice) -> SpinnerItem(key, "${voice.label} (PC)") }
            val wantsPc = AppConfig.connectionMode == "remote" && remote.isNotEmpty()
            voice.options(if (wantsPc) remote + mine else mine + remote)
            // "Only in the PC" starts with a voice of the PC; a later choice of the user stays.
            if (wantsPc && !pcFirst && voice.choice == SYSTEM) voice.setSelection(0)
            pcFirst = wantsPc
        }
    }

    private fun speak(button: View) {
        val words = text.text.toString().trim()
        if (words.isEmpty()) return toast(R.string.enter_text)
        app.job(button, status, R.string.working_voice, phone = voices[voice.choice]?.onPc != true) {
            val body = JSONObject().put("input", words).put("emotion", tone.choice).put("language", language.choice)
            val chosen = voices[voice.choice]
            when {
                chosen == null -> body.put("model", "system")
                chosen.source == "cloned" -> body.put("voice_id", chosen.id)
                else -> body.put("voice", chosen.id)
            }
            val url = if (chosen?.onPc == true) AppConfig.activeBaseUrl() + "/v1/audio/speech"
                else ApiClient.onPhone("/v1/audio/speech")
            val reply = withContext(Dispatchers.IO) { ApiClient.post(url, body) }
            if (!reply.ok || reply.bytes.isEmpty()) { status.text = app.failure(reply); return@job }
            val file = withContext(Dispatchers.IO) {
                OutputStore.store(app, "audio", ".wav", reply.bytes, "voice", mapOf("prompt" to words.take(200)))
                File(app.cacheDir, "tts.wav").apply { writeBytes(reply.bytes) }
            }
            status.setText(if (play(file)) R.string.done_voice else R.string.done_voice_no_playback)
        }
    }

    private fun play(file: File): Boolean {
        release()
        val next = MediaPlayer()
        return try {
            next.setDataSource(file.absolutePath)
            next.setOnCompletionListener { release() }
            next.prepare()
            next.start()
            player = next
            true
        } catch (e: Exception) {
            next.release()
            ConsoleLogger.log(ConsoleLogger.Level.ERROR, "voice", "playback failed: ${e.message}")
            false
        }
    }

    private fun release() {
        player?.release()
        player = null
    }

    private fun askConsent(file: Picked) {
        app.dialog(s(R.string.clone_consent_title)).setMessage(R.string.clone_consent)
            .setPositiveButton(R.string.clone_consent_yes) { _, _ -> clone(file) }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun clone(file: Picked) {
        app.job(id(R.id.btnCloneVoice), cloneStatus, R.string.working_clone, phone = true) {
            val fields = mapOf("name" to file.name.substringBeforeLast('.').take(40).ifBlank { "Voice" },
                "language" to "en", "consent" to "true")
            val reply = withContext(Dispatchers.IO) {
                ApiClient.upload("${ApiClient.PHONE}/v1/audio/voices/clone", fields, file.name, "audio/*") {
                    app.contentResolver.openInputStream(file.uri)
                }
            }
            if (reply.ok && reply.json?.optString("source") == "cloned") {
                cloneStatus.text = s(R.string.done_clone, reply.json?.optString("name").orEmpty())
                onShown()
            } else {
                cloneStatus.text = app.failure(reply)
            }
        }
    }

    override fun onStop() = release()
    override fun onDestroy() = release()

    companion object {
        private const val SYSTEM = "system"

        /** The phone calls the shown name "name", the PC calls it "label". */
        fun parse(answer: JSONObject?, onPc: Boolean): List<Voice> {
            val list = answer?.optJSONArray("voices") ?: return emptyList()
            return (0 until list.length()).mapNotNull { list.optJSONObject(it) }.mapNotNull { row ->
                val id = row.optString("id").ifBlank { return@mapNotNull null }
                val label = row.optString("name").ifBlank { row.optString("label") }.ifBlank { id }
                Voice(id, label, row.optString("source"), onPc)
            }
        }
    }
}
