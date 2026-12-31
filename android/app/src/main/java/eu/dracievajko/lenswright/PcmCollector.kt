package eu.dracievajko.lenswright

/**
 * Collects decoded sound as 16 kHz mono while it is being decoded.
 *
 * Only the result is kept: two bytes per sample. The decoder used to keep every
 * byte of the original as an object, which for twenty minutes of 48 kHz sound
 * needed more memory than Android gives to one app.
 */
class PcmCollector(private val fromRate: Int, private val toRate: Int = 16000) {
    private var data = ShortArray(toRate * 60)
    private var size = 0
    private val step = fromRate.toDouble() / toRate

    // Going down: the average of the input that one output sample covers.
    private var sum = 0.0
    private var filled = 0.0

    // Going up: a line between two neighbours.
    private var previous = 0f
    private var position = 0.0
    private var first = true

    fun add(sample: Float) {
        if (fromRate == toRate) return put(sample)
        if (step > 1) {
            var left = 1.0
            while (filled + left >= step) {
                val part = step - filled
                sum += sample * part
                put((sum / step).toFloat())
                left -= part
                sum = 0.0
                filled = 0.0
            }
            sum += sample * left
            filled += left
            return
        }
        if (first) {
            first = false
            previous = sample
            return
        }
        while (position < 1.0) {
            put((previous + position * (sample - previous)).toFloat())
            position += step
        }
        position -= 1.0
        previous = sample
    }

    private fun put(value: Float) {
        if (size == data.size) data = data.copyOf(size + size / 2)
        data[size++] = (value * 32768f).toInt().coerceIn(-32768, 32767).toShort()
    }

    fun toFloats(): FloatArray = FloatArray(size) { data[it] / 32768f }
}
