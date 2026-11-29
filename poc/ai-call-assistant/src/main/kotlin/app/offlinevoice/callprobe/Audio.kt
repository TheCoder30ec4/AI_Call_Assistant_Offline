package app.offlinevoice.callprobe

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Pure PCM16 audio helpers, kept free of Android classes so they run in host unit tests. */
object Audio {
    fun bytesToShorts(bytes: ByteArray, count: Int = bytes.size): ShortArray {
        val out = ShortArray(count / 2)
        ByteBuffer.wrap(bytes, 0, count).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out)
        return out
    }

    /** Converts generated speech, nominally -1 to 1, to PCM16. Clips rather than wraps. */
    fun floatsToPcm(samples: FloatArray): ByteArray {
        val output = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in samples) output.putShort((sample.coerceIn(-1f, 1f) * 32767).toInt().toShort())
        return output.array()
    }

    /**
     * Cleans caller audio before speech recognition: strips the DC offset and low-frequency hum/rumble
     * a phone line carries, then lifts a quiet call to a usable level. Done in place on a copy.
     *
     * Not a noise suppressor — Parakeet is trained on telephone-band speech and handles steady noise
     * well. This only removes the two things that actually hurt it: a DC/rumble baseline, and audio so
     * quiet the recogniser under-reads it.
     */
    // ponytail: one-pole high-pass + peak normalise. Add spectral noise gating only if real calls show
    // the ASR failing on noise this doesn't fix.
    fun cleanForAsr(samples: FloatArray): FloatArray {
        if (samples.isEmpty()) return samples
        val out = FloatArray(samples.size)
        // One-pole high-pass, ~80 Hz at 16 kHz. Removes DC and rumble, keeps all of the speech band.
        val alpha = 0.985f
        var prevIn = samples[0]
        var prevOut = 0f
        var peak = 0f
        for (i in samples.indices) {
            val x = samples[i]
            val y = alpha * (prevOut + x - prevIn)
            prevIn = x
            prevOut = y
            out[i] = y
            val mag = if (y < 0f) -y else y
            if (mag > peak) peak = mag
        }
        // Peak-normalise to 0.9 if the call is quiet, but never amplify near-silence into noise.
        if (peak in 0.02f..0.9f) {
            val gain = 0.9f / peak
            for (i in out.indices) out[i] *= gain
        }
        return out
    }

    /** The left channel (the caller) of a stereo PCM16 WAV recording, as floats. */
    fun leftChannel(wav: ByteArray): FloatArray {
        val frames = ((wav.size - 44) / 4).coerceAtLeast(0)
        return FloatArray(frames) {
            val o = 44 + it * 4
            ((wav[o + 1].toInt() shl 8) or (wav[o].toInt() and 0xff)).toShort() / 32768f
        }
    }

    /**
     * Mono PCM16 samples (as floats) and sample rate from a WAV. Walks the RIFF chunks; a `data` size of
     * 0, 0xFFFFFFFF or past the end (streamed WAV) reads to the end. Stereo keeps the left channel.
     */
    // ponytail: PCM16 only, no format-tag check. Add 8/24/32-bit or float if a source ever sends them.
    fun decodeWav(wav: ByteArray): Pair<FloatArray, Int> {
        require(wav.size >= 12 && String(wav, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(wav, 8, 4, Charsets.US_ASCII) == "WAVE") { "not a RIFF/WAVE file" }
        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        var rate = 0
        var channels = 1
        var pos = 12
        while (pos + 8 <= wav.size) {
            val id = String(wav, pos, 4, Charsets.US_ASCII)
            val size = buf.getInt(pos + 4).toLong() and 0xffffffffL
            val body = pos + 8
            if (id == "fmt " && body + 16 <= wav.size) {
                channels = buf.getShort(body + 2).toInt().coerceAtLeast(1)
                rate = buf.getInt(body + 4)
            } else if (id == "data") {
                require(rate > 0) { "WAV data before fmt chunk" }
                val end = if (size == 0L || body + size > wav.size) wav.size else (body + size).toInt()
                val frames = (end - body) / (2 * channels)
                return FloatArray(frames) { buf.getShort(body + it * 2 * channels) / 32768f } to rate
            }
            pos = (body + size + (size and 1)).coerceAtMost(wav.size.toLong()).toInt()
        }
        throw IllegalArgumentException("WAV has no data chunk")
    }

    /**
     * Incremental [decodeWav]: reads the RIFF header from [input], skips chunks up to `data`, then calls
     * [onBlock] with mono floats (left channel if stereo) and the sample rate as bytes arrive. A `data`
     * size of 0 or 0xFFFFFFFF (streamed WAV) reads to end of stream. Throws IllegalArgumentException on a
     * bad header and IOException on a truncated one.
     */
    // ponytail: PCM16 only, like decodeWav. Processes whatever each read() returns, no waiting to fill a block.
    fun streamWav(input: InputStream, onBlock: (FloatArray, Int) -> Unit) {
        fun fill(n: Int): ByteArray {
            val b = ByteArray(n)
            var got = 0
            while (got < n) {
                val r = input.read(b, got, n - got)
                if (r < 0) throw EOFException("WAV ended inside its header")
                got += r
            }
            return b
        }
        fun le(b: ByteArray, o: Int, n: Int): Long { var v = 0L; for (i in n - 1 downTo 0) v = (v shl 8) or (b[o + i].toLong() and 0xff); return v }
        val riff = fill(12)
        require(String(riff, 0, 4, Charsets.US_ASCII) == "RIFF" && String(riff, 8, 4, Charsets.US_ASCII) == "WAVE") { "not a RIFF/WAVE stream" }
        var rate = 0
        var channels = 1
        while (true) {
            val h = fill(8)
            val id = String(h, 0, 4, Charsets.US_ASCII)
            val size = le(h, 4, 4)
            if (id != "data") {
                var left = size + (size and 1) // chunks are word-aligned
                val body = if (id == "fmt " && size >= 16) fill(16).also { left -= 16 } else null
                if (body != null) { channels = le(body, 2, 2).toInt().coerceAtLeast(1); rate = le(body, 4, 4).toInt() }
                while (left > 0) left -= fill(minOf(left, 4096L).toInt()).size
                continue
            }
            require(rate > 0) { "WAV data before fmt chunk" }
            val frameBytes = 2 * channels
            var remaining = if (size == 0L || size == 0xffffffffL) Long.MAX_VALUE else size
            val buf = ByteArray(4096 / frameBytes * frameBytes + frameBytes)
            var held = 0
            while (remaining > 0) {
                val r = input.read(buf, held, minOf(buf.size - held.toLong(), remaining).toInt())
                if (r < 0) break
                remaining -= r
                held += r
                val frames = held / frameBytes
                if (frames > 0) {
                    val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
                    onBlock(FloatArray(frames) { bb.getShort(it * frameBytes) / 32768f }, rate)
                    held -= frames * frameBytes
                    System.arraycopy(buf, frames * frameBytes, buf, 0, held)
                }
            }
            return
        }
    }

    /** Linear resample of float samples from [fromRate] to [toRate]. Fine for speech. */
    // ponytail: linear interpolation, no anti-alias. Good enough since the call band-limits anyway.
    fun resample(samples: FloatArray, fromRate: Int, toRate: Int): FloatArray {
        if (fromRate == toRate || samples.isEmpty()) return samples
        val outLength = (samples.size.toLong() * toRate / fromRate).toInt()
        val out = FloatArray(outLength)
        val step = fromRate.toDouble() / toRate
        for (i in out.indices) {
            val pos = i * step
            val index = pos.toInt()
            val frac = (pos - index).toFloat()
            val a = samples[index]
            val b = if (index + 1 < samples.size) samples[index + 1] else a
            out[i] = a + (b - a) * frac
        }
        return out
    }

    /** Halves the sample rate of PCM16 audio by averaging pairs. */
    // ponytail: no anti-alias filter. Fine here because the models already output narrowband speech.
    fun halveRate(pcm: ByteArray): ByteArray {
        val input = bytesToShorts(pcm)
        val output = ByteBuffer.allocate(input.size / 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until input.size / 2) output.putShort(((input[2 * i] + input[2 * i + 1]) / 2).toShort())
        return output.array()
    }

    /** Standard 44-byte header for PCM16. */
    fun wavHeader(dataBytes: Int, sampleRate: Int, channels: Int = 1): ByteArray =
        ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + dataBytes); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(channels.toShort())
            putInt(sampleRate); putInt(sampleRate * 2 * channels); putShort((2 * channels).toShort()); putShort(16)
            put("data".toByteArray()); putInt(dataBytes)
        }.array()

    /** Two mono PCM16 tracks into one stereo track. The shorter one is padded with silence. */
    fun interleave(left: ByteArray, right: ByteArray): ByteArray {
        val frames = maxOf(left.size, right.size) / 2
        val out = ByteArray(frames * 4)
        for (i in 0 until frames) {
            if (2 * i + 1 < left.size) {
                out[4 * i] = left[2 * i]
                out[4 * i + 1] = left[2 * i + 1]
            }
            if (2 * i + 1 < right.size) {
                out[4 * i + 2] = right[2 * i]
                out[4 * i + 3] = right[2 * i + 1]
            }
        }
        return out
    }
}

/**
 * Streaming [Audio.resample]: feed input chunks to [push], then [flush] once; the concatenated output
 * matches a one-shot resample of the whole signal, with no clicks at chunk boundaries.
 */
// ponytail: linear interpolation like Audio.resample. Keeps unconsumed input as a tail, so push() holds back
// the last sample until the next chunk (or flush) supplies its right-hand neighbour.
class StreamResampler(private val fromRate: Int, private val toRate: Int) {
    private val step = fromRate.toDouble() / toRate
    private var tail = FloatArray(0) // input from absolute index [base]
    private var base = 0L
    private var emitted = 0L
    private var total = 0L

    fun push(input: FloatArray): FloatArray {
        if (fromRate == toRate) return input
        total += input.size
        val buf = tail + input
        val out = FloatArray((buf.size / step).toInt() + 2)
        var n = 0
        while (true) {
            val pos = emitted * step - base
            val i = pos.toInt()
            if (i + 1 >= buf.size) break
            out[n++] = buf[i] + (buf[i + 1] - buf[i]) * (pos - i).toFloat()
            emitted++
        }
        val drop = (emitted * step - base).toInt().coerceIn(0, buf.size)
        tail = buf.copyOfRange(drop, buf.size)
        base += drop
        return out.copyOf(n)
    }

    /** The samples [push] held back at the end of the signal. Call once, after the last push. */
    fun flush(): FloatArray {
        if (fromRate == toRate || total == 0L) return FloatArray(0)
        val out = FloatArray((total * toRate / fromRate - emitted).toInt().coerceAtLeast(0))
        var n = 0
        while (n < out.size) {
            val pos = emitted * step - base
            val i = pos.toInt()
            if (i >= tail.size) break
            val b = if (i + 1 < tail.size) tail[i + 1] else tail[i]
            out[n++] = tail[i] + (b - tail[i]) * (pos - i).toFloat()
            emitted++
        }
        return out.copyOf(n)
    }
}
