package eu.dracievajko.lenswright

import android.content.Context
import android.os.Process
import android.os.SystemClock
import java.io.File

/** Puts in order what stays when Android or the user ends the app in the middle of work. */
object Leftovers {
    /** Names of our own working files in the cache; engine caches and the update are not among them. */
    private val WORKING = TempFiles.WORKING

    private fun markers(ctx: Context) = File(ctx.filesDir, "unfinished")

    /** The transcript [name] is being written; [ended] must follow. */
    fun started(ctx: Context, name: String) {
        markers(ctx).mkdirs()
        File(markers(ctx), name).writeText("")
    }

    fun ended(ctx: Context, name: String) { File(markers(ctx), name).delete() }

    private fun processStart(): Long =
        System.currentTimeMillis() - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())

    /** Only files older than this process: nobody can be using them. Blocking. */
    fun clean(ctx: Context, before: Long = processStart()) {
        ctx.cacheDir.listFiles().orEmpty()
            .filter { it.lastModified() < before && WORKING.matches(it.name) }
            .forEach { TempFiles.deleteTree(it) }
        markers(ctx).listFiles().orEmpty().filter { it.lastModified() < before }.forEach { marker ->
            val text = File(OutputStore.kindDir(ctx, "text"), marker.name)
            if (text.isFile) OutputStore.publish(ctx, text)
            marker.delete()
        }
    }
}
