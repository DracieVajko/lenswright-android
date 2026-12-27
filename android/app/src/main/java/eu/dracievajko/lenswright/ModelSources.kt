package eu.dracievajko.lenswright

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** A file offered by a repository or picked in the phone. */
data class RemoteFile(val path: String, val url: String, val size: Long, val sha256: String = "") {
    val name: String get() = path.substringAfterLast('/')
}

/** One installable model: every file it needs, and what it is good for. */
data class ModelBundle(val name: String, val kind: String, val files: List<RemoteFile>) {
    val size: Long get() = files.sumOf { it.size }
}

/** Finds which files belong together and what they are for. Pure and unit-tested. */
object ModelFiles {
    private val SPLIT = Regex("-\\d{5}-of-\\d{5}\\.gguf$", RegexOption.IGNORE_CASE)
    private val PICTURES = Regex("diffusion|dreamshaper|sd[-_]?(turbo|xl|v?1|v?2|3)|sdxl|flux|lcm|realistic", RegexOption.IGNORE_CASE)
    private val VOICES = Regex("tts|vits|kokoro|supertonic", RegexOption.IGNORE_CASE)
    /** Voices that need the espeak library or an engine this app does not have. */
    private val OTHER_VOICES = Regex("piper|mimic3|kitten|matcha|icefall|inflect", RegexOption.IGNORE_CASE)
    /** Archives with a program, not a model. */
    private val PROGRAMS = Regex("linux|osx|macos|win-|windows|android|ios|jni|-lib|no-tts|shared|static", RegexOption.IGNORE_CASE)
    private val HEARING = Regex("asr|parakeet|transducer|whisper", RegexOption.IGNORE_CASE)
    private const val MIN_CHECKPOINT = 500_000_000L

    private fun isProjector(name: String) = name.contains("mmproj", true) || name.contains("projector", true)

    /**
     * Everything in [files] this app can run. [hint] is the name of the repository
     * and its declared task; it decides where the name of a file does not.
     */
    fun choices(files: List<RemoteFile>, hint: String = ""): List<ModelBundle> {
        val out = ArrayList<ModelBundle>()
        fun ext(f: RemoteFile) = f.name.substringAfterLast('.', "").lowercase()
        fun hinted(f: RemoteFile, rule: Regex) = rule.containsMatchIn(f.name) || rule.containsMatchIn(hint)

        val gguf = files.filter { ext(it) == "gguf" && !SPLIT.containsMatchIn(it.name) }
        // Half precision first: it is exact enough and every engine reads it.
        val projector = gguf.filter { isProjector(it.name) }.minWithOrNull(compareBy(
            { listOf("f16", "q8").indexOfFirst { q -> q in it.name.lowercase() && "bf16" !in it.name.lowercase() }.let { i -> if (i < 0) 9 else i } },
            { it.size }))
        for (f in gguf.filterNot { isProjector(it.name) }) {
            val kind = when {
                projector != null && hinted(f, HEARING) -> "audio"
                projector != null -> "vlm"
                hinted(f, PICTURES) || "text-to-image" in hint -> "image"
                hinted(f, HEARING) || hinted(f, VOICES) -> continue
                else -> "vlm"
            }
            out += ModelBundle(stem(f), kind, listOfNotNull(f, projector?.takeIf { kind != "image" }))
        }
        files.filter { ext(it) == "safetensors" && '/' !in it.path && (it.size == 0L || it.size >= MIN_CHECKPOINT) }
            .filter { hinted(it, PICTURES) || "text-to-image" in hint }
            .forEach { out += ModelBundle(stem(it), "image", listOf(it)) }
        files.filter { ext(it) == "bin" && it.name.startsWith("ggml-") }
            .forEach { out += ModelBundle(stem(it), "audio", listOf(it)) }
        for (param in files.filter { ext(it) == "param" }) {
            val weights = files.firstOrNull { it.path == param.path.removeSuffix("param") + "bin" } ?: continue
            out += ModelBundle(stem(param), "upscale", listOf(param, weights))
        }
        files.filter { it.name.endsWith(".tar.bz2", true) && !PROGRAMS.containsMatchIn(it.name) && !OTHER_VOICES.containsMatchIn(it.name) }.forEach {
            if (hinted(it, HEARING)) out += ModelBundle(stem(it), "audio", listOf(it))
            else if (hinted(it, VOICES)) out += ModelBundle(stem(it), "tts", listOf(it))
        }
        // An unpacked transducer (Parakeet): several networks and one list of words.
        files.firstOrNull { it.name == "tokens.txt" }?.let { tokens ->
            val folder = tokens.path.removeSuffix("tokens.txt")
            fun part(name: String) = files.filter { it.path.startsWith(folder + name) && ext(it) == "onnx" }
                .let { found -> found.firstOrNull { "int8" in it.name } ?: found.firstOrNull() }
            val parts = listOf("encoder", "decoder", "joiner").mapNotNull { part(it) }
            if (parts.size == 3) out += ModelBundle(hint.substringBefore(' ').substringAfterLast('/').ifBlank { "speech" }, "audio", parts + tokens)
        }
        return out.distinctBy { it.files.map(RemoteFile::path) }
    }

    private fun stem(f: RemoteFile) = f.name.removeSuffix(".tar.bz2").let { if (it == f.name) it.substringBeforeLast('.') else it }
}

/** Looks for models on Hugging Face and GitHub. Only the words the user typed are sent. */
object ModelSources {
    enum class Site { HUGGING_FACE, GITHUB }

    data class Repo(val site: Site, val id: String, val popularity: Long, val task: String = "", val release: String = "")

    private const val MAX_ANSWER = 24_000_000
    private val NAME = Regex("^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$")

    /** "owner/name" out of a pasted link or name; null when it is something else. */
    fun repoIn(site: Site, text: String): String? {
        val host = if (site == Site.GITHUB) "github.com/" else "huggingface.co/"
        val path = text.trim().removePrefix("https://").removePrefix("http://").removePrefix("www.").removePrefix(host)
        val name = path.split('/', '?', '#').filter { it.isNotEmpty() }.take(2).joinToString("/").removeSuffix(".git")
        return name.takeIf { NAME.matches(it) && (host in text || path.count { c -> c == '/' } == 1) }
    }

    /** The release in a pasted GitHub link (".../releases/tag/v1"), or "". */
    internal fun releaseIn(text: String): String =
        Regex("/releases/tag/([A-Za-z0-9._+-]+)").find(text)?.groupValues?.get(1).orEmpty()

    fun search(site: Site, words: String): List<Repo> {
        repoIn(site, words)?.let { return listOf(Repo(site, it, 0, release = releaseIn(words))) }
        val query = URLEncoder.encode(words.trim(), "UTF-8")
        return if (site == Site.HUGGING_FACE) {
            val found = JSONArray(get("https://huggingface.co/api/models?search=$query&sort=downloads&limit=30"))
            (0 until found.length()).map { found.getJSONObject(it) }
                .map { Repo(site, it.getString("id"), it.optLong("downloads"), it.optString("pipeline_tag")) }
        } else {
            val found = JSONObject(get("https://api.github.com/search/repositories?q=$query&sort=stars&per_page=30")).getJSONArray("items")
            (0 until found.length()).map { found.getJSONObject(it) }
                .map { Repo(site, it.getString("full_name"), it.optLong("stargazers_count")) }
        }.filter { NAME.matches(it.id) }
    }

    /** The models in [repo] this app can run. */
    fun choices(repo: Repo): List<ModelBundle> {
        require(NAME.matches(repo.id)) { "invalid repository name" }
        return if (repo.site == Site.HUGGING_FACE) {
            val info = JSONObject(get("https://huggingface.co/api/models/${repo.id}?blobs=true"))
            ModelFiles.choices(huggingFaceFiles(repo.id, info), "${repo.id} ${info.optString("pipeline_tag", repo.task)}")
        } else if (repo.release.isNotEmpty()) {
            val release = JSONObject(get("https://api.github.com/repos/${repo.id}/releases/tags/${encode(repo.release)}"))
            ModelFiles.choices(releaseFiles(JSONArray().put(release)), repo.id)
        } else {
            val releases = ModelFiles.choices(releaseFiles(JSONArray(get("https://api.github.com/repos/${repo.id}/releases?per_page=10"))), repo.id)
            releases.ifEmpty {
                val tree = JSONObject(get("https://api.github.com/repos/${repo.id}/git/trees/HEAD?recursive=1"))
                ModelFiles.choices(treeFiles(repo.id, tree), repo.id)
            }
        }
    }

    internal fun huggingFaceFiles(id: String, info: JSONObject): List<RemoteFile> {
        val commit = info.optString("sha").ifBlank { "main" }
        return objects(info.optJSONArray("siblings")).map { f ->
            val path = f.getString("rfilename")
            RemoteFile(path, "https://huggingface.co/$id/resolve/$commit/${encode(path)}", f.optLong("size"),
                f.optJSONObject("lfs")?.optString("sha256").orEmpty())
        }
    }

    internal fun releaseFiles(releases: JSONArray): List<RemoteFile> =
        objects(releases).flatMap { objects(it.optJSONArray("assets")) }.map { a ->
            RemoteFile(a.getString("name"), a.getString("browser_download_url"), a.optLong("size"),
                a.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:").orEmpty())
        }.distinctBy { it.name }

    internal fun treeFiles(id: String, tree: JSONObject): List<RemoteFile> {
        val commit = tree.optString("sha").ifBlank { "HEAD" }
        return objects(tree.optJSONArray("tree")).filter { it.optString("type") == "blob" }.map { f ->
            val path = f.getString("path")
            RemoteFile(path, "https://raw.githubusercontent.com/$id/$commit/${encode(path)}", f.optLong("size"))
        }
    }

    private fun objects(array: JSONArray?): List<JSONObject> =
        if (array == null) emptyList() else (0 until array.length()).mapNotNull { array.optJSONObject(it) }

    private fun encode(path: String) = path.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

    private fun get(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("User-Agent", "Lenswright")
            conn.setRequestProperty("Accept", "application/json")
            val token = AppConfig.hfToken.trim()
            if (token.isNotEmpty() && ResumableDownload.isHuggingFace(url)) conn.setRequestProperty("Authorization", "Bearer $token")
            if (conn.responseCode !in 200..299) throw IOException("HTTP ${conn.responseCode}")
            val out = java.io.ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    if (out.size() > MAX_ANSWER) throw IOException("the answer is too large")
                }
            }
            return out.toString("UTF-8")
        } finally {
            conn.disconnect()
        }
    }
}
