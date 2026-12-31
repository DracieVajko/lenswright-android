package eu.dracievajko.lenswright

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import kotlinx.coroutines.delay
import java.io.Closeable
import java.io.File
import java.net.InetSocketAddress

/**
 * Notices that the caller of a request has closed the connection.
 *
 * Ktor's CIO server does not look at a connection while it works on an answer,
 * so a cancelled upload was sent to the PC to its very end. The system knows:
 * the socket of this process with the same two ports is asked directly.
 *
 * A caller that closes only its sending half counts as gone too, as it does
 * for other servers that stand in front of another one.
 */
object HangUp {
    private const val TAG = "HangUp"
    private const val EVERY_MS = 500L

    /** From the Linux header; Android has no name for it. */
    private const val POLLRDHUP = 0x2000

    /** An open connection that can be asked whether the other side has left. */
    interface Line : Closeable { fun left(): Boolean }

    /** Replaced in tests, which run without the Android system. */
    @Volatile var find: (localPort: Int, remotePort: Int) -> Line? = ::systemLine

    /** Returns when the caller has left; never when that cannot be seen. */
    suspend fun await(localPort: Int, remotePort: Int) {
        val line = find(localPort, remotePort) ?: return kotlinx.coroutines.awaitCancellation()
        line.use { while (!it.left()) delay(EVERY_MS) }
    }

    private fun systemLine(localPort: Int, remotePort: Int): Line? = try {
        File("/proc/self/fd").list().orEmpty().firstNotNullOfOrNull { name ->
            // A file may be closed at any moment; then it is not the one.
            runCatching { socket(name, localPort, remotePort) }.getOrNull()
        }
    } catch (e: Throwable) {
        Log.w(TAG, "connections cannot be watched: ${e.message}")
        null
    }

    private fun socket(name: String, localPort: Int, remotePort: Int): Line? {
        if (!Os.readlink("/proc/self/fd/$name").startsWith("socket:")) return null
        val copy = ParcelFileDescriptor.fromFd(name.toInt())
        val same = runCatching {
            (Os.getsockname(copy.fileDescriptor) as? InetSocketAddress)?.port == localPort &&
                (Os.getpeername(copy.fileDescriptor) as? InetSocketAddress)?.port == remotePort
        }.getOrDefault(false)
        if (!same) {
            copy.close()
            return null
        }
        return object : Line {
            override fun left(): Boolean {
                val gone = POLLRDHUP or OsConstants.POLLHUP or OsConstants.POLLERR
                val poll = StructPollfd().apply { fd = copy.fileDescriptor; events = POLLRDHUP.toShort() }
                return Os.poll(arrayOf(poll), 0) > 0 && (poll.revents.toInt() and gone) != 0
            }

            override fun close() = copy.close()
        }
    }
}
