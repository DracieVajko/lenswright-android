package eu.dracievajko.lenswright

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Plain JVM: a fake cache and models folder, never the real ones. */
class TempFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val now = 10_000_000L
    private fun file(dir: File, name: String, size: Int = 10, time: Long = 1_000) =
        File(dir, name).apply { parentFile?.mkdirs(); writeBytes(ByteArray(size)); setLastModified(time) }

    @Test fun removesOwnTempAndKeepsEverythingElse() {
        val cache = tmp.newFolder("cache")
        val models = tmp.newFolder("models")
        val upload = file(cache, "upload-1.audio", 100)
        val job = File(cache, "video_job_1").apply { mkdirs() }
        file(job, "input.mp4", 50)
        job.setLastModified(1_000)
        val update = file(File(cache, "updates"), "lenswright-1.2.apk", 30)
        val partial = file(File(models, "whisper"), "ggml.bin.part", 20)
        // Not ours to remove: models, engine cache, playback file, settings.
        val model = file(File(models, "whisper"), "ggml.bin", 1000)
        val engine = file(File(cache, "litertlm-ocr"), "engine.bin")
        val playing = file(cache, "tts.wav")
        val prefs = file(tmp.newFolder("shared_prefs"), "app.xml")

        val seen = TempFiles.measure(cache, listOf(models), now)
        assertEquals(TempFiles.Report(items = 4, bytes = 200), seen)
        assertEquals(seen, TempFiles.clean(cache, listOf(models), now))
        listOf(upload, job, update, partial).forEach { assertFalse(it.path, it.exists()) }
        listOf(model, engine, playing, prefs).forEach { assertTrue(it.path, it.exists()) }
    }

    @Test fun recentFilesStay() {
        val cache = tmp.newFolder("cache")
        val fresh = file(cache, "upload-2.audio", time = now)
        assertEquals(0, TempFiles.clean(cache, emptyList(), now - 1).items)
        assertTrue(fresh.exists())
    }

    @Test fun missingFoldersAreFine() {
        val gone = File(tmp.root, "nope")
        assertEquals(TempFiles.Report(), TempFiles.clean(gone, listOf(gone), now))
    }

    @Test fun undeletableEntryIsSkippedWithoutCrash() {
        val cache = tmp.newFolder("cache")
        val job = File(cache, "video_job_2").apply { mkdirs() }
        val inner = file(job, "frame.png")
        job.setLastModified(1_000)
        // Windows: an open file cannot be deleted. POSIX: a read-only folder keeps its file.
        val windows = System.getProperty("os.name").startsWith("Windows")
        val open = java.io.FileInputStream(inner)
        if (!windows) {
            // Root ignores the permission; then there is nothing to test here.
            assumeTrue(job.setWritable(false) && !runCatching { File(job, "probe").createNewFile() }.getOrDefault(false))
        }
        try {
            val report = TempFiles.clean(cache, emptyList(), now)
            assertEquals(1, report.skipped)
            assertTrue(inner.exists())
        } finally {
            open.close()
            job.setWritable(true)
        }
    }

    @Test fun linksAreNeverFollowed() {
        val cache = tmp.newFolder("cache")
        val outside = tmp.newFolder("outside")
        val precious = file(outside, "precious.bin")
        val job = File(cache, "video_job_3").apply { mkdirs() }
        val made = runCatching {
            Files.createSymbolicLink(File(job, "link").toPath(), outside.toPath())
            Files.createSymbolicLink(File(cache, "upload-link").toPath(), outside.toPath())
        }.isSuccess
        assumeTrue("no permission to create links", made)
        job.setLastModified(1_000)
        TempFiles.clean(cache, listOf(cache), now)
        assertTrue(precious.exists())
        assertFalse(job.exists())
    }
}
