package app.offlinevoice.callprobe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GroqTest {
    private fun chunk(delta: String) = """data: {"id":"x","choices":[{"index":0,"delta":$delta,"finish_reason":null}]}"""

    @Test fun deltaOfContentChunk() = assertEquals("Hello", Groq.deltaOf(chunk("""{"content":"Hello"}""")))

    @Test fun deltaOfEmptyAndRoleOnly() {
        assertNull(Groq.deltaOf(chunk("""{"role":"assistant","content":""}""")))
        assertNull(Groq.deltaOf(chunk("""{"role":"assistant"}""")))
        assertNull(Groq.deltaOf(chunk("""{"content":null}""")))
    }

    @Test fun deltaOfDoneAndNonData() {
        assertNull(Groq.deltaOf("data: [DONE]"))
        assertNull(Groq.deltaOf(": keep-alive"))
        assertNull(Groq.deltaOf(""))
    }

    @Test fun deltaOfUnescapes() {
        assertEquals("say \"hi\"\nbye", Groq.deltaOf(chunk("""{"content":"say \"hi\"\nbye"}""")))
        assertEquals("café é", Groq.deltaOf(chunk("""{"content":"café é"}""")))
        assertEquals("a\\b", Groq.deltaOf(chunk("""{"content":"a\\b"}""")))
    }

    private fun wav(rate: Int, channels: Int, samples: ShortArray, extra: ByteArray = ByteArray(0), dataSize: Int = samples.size * 2): ByteArray {
        val head = Audio.wavHeader(0, rate, channels)
        val data = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply { samples.forEach { putShort(it) } }.array()
        val dataHdr = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).apply { put("data".toByteArray()); putInt(dataSize) }.array()
        return head.copyOfRange(0, 36) + extra + dataHdr + data
    }

    @Test fun decodesPlainWav() {
        val (s, rate) = Audio.decodeWav(wav(16000, 1, shortArrayOf(0, 16384, -32768)))
        assertEquals(16000, rate)
        assertEquals(listOf(0f, 0.5f, -1f), s.toList())
    }

    @Test fun skipsListChunk() {
        val list = ByteBuffer.allocate(8 + 5 + 1).order(ByteOrder.LITTLE_ENDIAN)
            .apply { put("LIST".toByteArray()); putInt(5); put(ByteArray(5)) }.array() // odd size, padded
        val (s, rate) = Audio.decodeWav(wav(24000, 1, shortArrayOf(16384, 16384), list))
        assertEquals(24000, rate)
        assertEquals(listOf(0.5f, 0.5f), s.toList())
    }

    @Test fun streamedSizesReadToEnd() {
        val pcm = shortArrayOf(16384, -16384)
        assertEquals(2, Audio.decodeWav(wav(16000, 1, pcm, dataSize = -1)).first.size)
        assertEquals(2, Audio.decodeWav(wav(16000, 1, pcm, dataSize = 0)).first.size)
        assertEquals(2, Audio.decodeWav(wav(16000, 1, pcm, dataSize = 1000)).first.size)
    }

    @Test fun stereoKeepsLeft() {
        val (s, _) = Audio.decodeWav(wav(8000, 2, shortArrayOf(16384, 1, -16384, 2)))
        assertEquals(listOf(0.5f, -0.5f), s.toList())
    }

    @Test fun rejectsNonRiff() {
        assertThrows(IllegalArgumentException::class.java) { Audio.decodeWav("not a wav file at all".toByteArray()) }
    }

    /** Throws "closed" on any read after close, like the real HTTP stream. */
    private class StrictStream(bytes: ByteArray) : java.io.ByteArrayInputStream(bytes) {
        var closed = false
        override fun read(): Int { if (closed) throw java.io.IOException("closed"); return super.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int { if (closed) throw java.io.IOException("closed"); return super.read(b, off, len) }
        override fun close() { closed = true }
    }

    @Test fun readSseReturnsTextAndLeavesStreamDrainable() {
        val sse = chunk("""{"role":"assistant","content":""}""") + "\n\n" + chunk("""{"content":"Hel"}""") + "\n\n" +
            chunk("""{"content":"lo"}""") + "\n\ndata: [DONE]\n\n"
        val stream = StrictStream(sse.toByteArray())
        val got = mutableListOf<String>()
        assertEquals("Hello", Groq.readSse(stream, { got += it }))
        assertEquals(listOf("Hel", "lo"), got)
        stream.readBytes() // call()'s keep-alive drain must not throw "closed"
    }

    @Test fun streamResamplerMatchesOneShot() {
        val sine = FloatArray(24000) { Math.sin(2 * Math.PI * 440 * it / 24000).toFloat() }
        val rnd = java.util.Random(7)
        val rs = StreamResampler(24000, 16000)
        var out = FloatArray(0)
        var i = 0
        while (i < sine.size) {
            val n = minOf(1 + rnd.nextInt(2000), sine.size - i)
            out += rs.push(sine.copyOfRange(i, i + n))
            i += n
        }
        out += rs.flush()
        val want = Audio.resample(sine, 24000, 16000)
        assertEquals(want.size, out.size)
        for (k in want.indices) assertEquals(want[k], out[k], 1e-3f)
    }

    /** Hands out at most 3 bytes per read, like a slow socket. */
    private class Trickle(bytes: ByteArray) : java.io.ByteArrayInputStream(bytes) {
        override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 3))
    }

    @Test fun streamWavHandlesTrickleListAndUnknownSize() {
        val list = ByteBuffer.allocate(8 + 4).order(ByteOrder.LITTLE_ENDIAN)
            .apply { put("LIST".toByteArray()); putInt(4); put("INFO".toByteArray()) }.array()
        val pcm = ShortArray(5000) { (it % 100 * 300 - 15000).toShort() }
        val bytes = wav(24000, 1, pcm, list, dataSize = -1)
        var rateSeen = 0
        var got = FloatArray(0)
        Audio.streamWav(Trickle(bytes)) { s, r -> rateSeen = r; got += s }
        assertEquals(24000, rateSeen)
        assertEquals(Audio.decodeWav(bytes).first.toList(), got.toList())
    }

    @Test fun streamWavStereoLeftAndBadHeader() {
        val got = mutableListOf<Float>()
        Audio.streamWav(Trickle(wav(8000, 2, shortArrayOf(16384, 1, -16384, 2)))) { s, _ -> got += s.toList() }
        assertEquals(listOf(0.5f, -0.5f), got)
        assertThrows(IllegalArgumentException::class.java) { Audio.streamWav("not a wav file at all".byteInputStream()) { _, _ -> } }
    }
}
