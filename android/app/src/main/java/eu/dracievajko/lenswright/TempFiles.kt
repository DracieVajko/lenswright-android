package eu.dracievajko.lenswright

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Lenswright's own temporary files, for Settings > Remove temporary files.
 *
 * Only an explicit list is touched: our working files in the cache, the
 * update download, and unfinished downloads (`*.part`). Downloaded models,
 * engine caches, settings, outputs and the user's files are never touched.
 * Links are never followed, and a file that cannot be deleted is skipped.
 */
object TempFiles {
    /** Names of our own working files and folders directly in the cache. */
    val WORKING = Regex(
        "(upload-|forward-|model-upload-|asr-|ffmpeg_in_|ffmpeg_out_|doc_|vlm_|ocr_|ocr-|caption-|vocr_|" +
            "les-|task-|tools-|lenswright_tts_|video_job_|sd-|temp_audio_).+",
    )

    /** The update download, also in the cache. */
    const val UPDATES = "updates"

    /** The button skips what changed in the last minutes: running work may still use it. */
    const val MANUAL_AGE_MS = 10 * 60 * 1000L

    data class Report(val items: Int = 0, val bytes: Long = 0, val skipped: Int = 0)

    private fun isLink(file: File) = Files.isSymbolicLink(file.toPath())

    /**
     * What may go: entries of [cacheDir] and unfinished downloads under
     * [partialRoots], all changed before [before] (epoch ms).
     */
    fun candidates(cacheDir: File, partialRoots: List<File>, before: Long): List<File> {
        val found = mutableListOf<File>()
        cacheDir.listFiles().orEmpty()
            .filter { !isLink(it) && WORKING.matches(it.name) && it.lastModified() < before }
            .forEach { found += it }
        File(cacheDir, UPDATES).takeIf { it.isDirectory && !isLink(it) }?.listFiles().orEmpty()
            .filter { !isLink(it) && it.lastModified() < before }
            .forEach { found += it }
        partialRoots.forEach { root -> partials(root, before, found) }
        return found
    }

    /** `*.part` files under [dir], without entering links. */
    private fun partials(dir: File, before: Long, into: MutableList<File>) {
        if (isLink(dir) || !Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        dir.listFiles().orEmpty().forEach { child ->
            when {
                isLink(child) -> Unit
                child.isDirectory -> partials(child, before, into)
                child.name.endsWith(".part") && child.lastModified() < before -> into += child
            }
        }
    }

    /** Size of a file or folder, links counted as nothing. */
    fun sizeOf(file: File): Long = when {
        isLink(file) -> 0
        file.isDirectory -> file.listFiles().orEmpty().sumOf { sizeOf(it) }
        else -> file.length()
    }

    fun measure(cacheDir: File, partialRoots: List<File>, before: Long): Report {
        val all = candidates(cacheDir, partialRoots, before)
        return Report(items = all.size, bytes = all.sumOf { sizeOf(it) })
    }

    fun clean(cacheDir: File, partialRoots: List<File>, before: Long): Report {
        var items = 0
        var bytes = 0L
        var skipped = 0
        for (entry in candidates(cacheDir, partialRoots, before)) {
            val size = sizeOf(entry)
            if (deleteTree(entry)) {
                items++
                bytes += size
            } else {
                skipped++
                bytes += (size - sizeOf(entry)).coerceAtLeast(0)
            }
        }
        return Report(items, bytes, skipped)
    }

    /** Delete without following links: a link inside is removed, never its target. */
    fun deleteTree(file: File): Boolean {
        if (!isLink(file) && file.isDirectory) {
            file.listFiles().orEmpty().forEach { deleteTree(it) }
        }
        return runCatching { Files.deleteIfExists(file.toPath()) }.isSuccess && !Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)
    }
}
