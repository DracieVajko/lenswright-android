package eu.dracievajko.lenswright

import android.provider.MediaStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LeftoversTest {
    private val context = RuntimeEnvironment.getApplication()

    private fun file(dir: File, name: String, time: Long) = File(dir, name).apply { writeText("x"); setLastModified(time) }

    @Test fun onlyOldWorkingFilesGoAway() {
        val old = file(context.cacheDir, "upload-1.audio", 1_000)
        val running = file(context.cacheDir, "upload-2.audio", 9_000)
        val foreign = file(context.cacheDir, "tts.wav", 1_000)
        val engine = File(context.cacheDir, "litertlm-ocr").apply { mkdirs(); setLastModified(1_000) }
        Leftovers.clean(context, before = 5_000)
        assertFalse(old.exists())
        assertTrue(running.exists() && foreign.exists() && engine.exists())
    }

    @Test fun anUnfinishedTranscriptIsPublishedOnce() {
        val text = file(OutputStore.kindDir(context, "text"), "a-partial.txt", 1_000)
        Leftovers.started(context, text.name)
        File(context.filesDir, "unfinished/${text.name}").setLastModified(1_000)
        fun published() = shadowOf(context.contentResolver).insertStatements.count { it.uri == MediaStore.Downloads.EXTERNAL_CONTENT_URI }
        Leftovers.clean(context, before = 5_000)
        Leftovers.clean(context, before = 5_000)
        assertEquals(1, published())
        assertTrue("the text stays in Files", text.exists())
    }

    @Test fun aRunningTranscriptIsLeftAlone() {
        Leftovers.started(context, "b-partial.txt")
        Leftovers.clean(context, before = 5_000)
        assertTrue(File(context.filesDir, "unfinished/b-partial.txt").exists())
        Leftovers.ended(context, "b-partial.txt")
        assertFalse(File(context.filesDir, "unfinished/b-partial.txt").exists())
    }
}
