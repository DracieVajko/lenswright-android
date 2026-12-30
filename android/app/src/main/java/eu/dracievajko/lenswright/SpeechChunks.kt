package eu.dracievajko.lenswright

/** Where to cut a long recording, so a cut does not fall into the middle of a word. */
object SpeechChunks {
    private const val RATE = 16000
    private const val FRAME = RATE / 10

    /**
     * Parts of at most [maxSeconds]. A cut is made in the quietest tenth of a
     * second within the last [searchSeconds] of a part.
     */
    fun plan(samples: FloatArray, maxSeconds: Int, searchSeconds: Int): List<IntRange> {
        val longest = maxSeconds * RATE
        val search = searchSeconds.coerceIn(0, maxSeconds / 2) * RATE
        val parts = ArrayList<IntRange>()
        var start = 0
        while (samples.size - start > longest) {
            val end = quietest(samples, start + longest - search, start + longest)
            parts += start until end
            start = end
        }
        if (start < samples.size) parts += start until samples.size
        return parts
    }

    private fun quietest(samples: FloatArray, from: Int, to: Int): Int {
        var best = to
        var lowest = Float.MAX_VALUE
        var at = from
        while (at + FRAME <= to) {
            var energy = 0f
            for (i in at until at + FRAME) energy += samples[i] * samples[i]
            // On a tie the later cut wins: fewer parts.
            if (energy <= lowest) {
                lowest = energy
                best = at + FRAME / 2
            }
            at += FRAME
        }
        return best
    }
}
