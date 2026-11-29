package app.offlinevoice.callprobe

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeLogicTest {
    @Test fun tailscaleAddressesAreRecognised() {
        assertTrue(BridgeLogic.isTailscaleHost("100.64.0.1"))
        assertTrue(BridgeLogic.isTailscaleHost("100.100.100.100"))
        assertTrue(BridgeLogic.isTailscaleHost("100.127.255.255"))
        assertFalse(BridgeLogic.isTailscaleHost("100.63.255.255"))
        assertFalse(BridgeLogic.isTailscaleHost("100.128.0.1"))
        assertFalse(BridgeLogic.isTailscaleHost("101.64.0.1"))
        assertFalse(BridgeLogic.isTailscaleHost("10.0.0.1"))
        assertFalse(BridgeLogic.isTailscaleHost("192.168.1.10"))
        assertFalse(BridgeLogic.isTailscaleHost("100.64.0.256"))
        assertFalse(BridgeLogic.isTailscaleHost("100.064.0.1")) // leading zero: some resolvers read octal
        assertFalse(BridgeLogic.isTailscaleHost("100.64.0.1.example.com"))
        assertFalse(BridgeLogic.isTailscaleHost("100.64.0"))
    }

    @Test fun tailnetNamesAreRecognised() {
        assertTrue(BridgeLogic.isTailscaleHost("voice.tail1234.ts.net"))
        assertTrue(BridgeLogic.isTailscaleHost("Voice.Tail1234.TS.NET"))
        assertTrue(BridgeLogic.isTailscaleHost("voice.tail1234.ts.net."))
        assertFalse(BridgeLogic.isTailscaleHost("ts.net"))
        assertFalse(BridgeLogic.isTailscaleHost("evilts.net"))
        assertFalse(BridgeLogic.isTailscaleHost("voice.ts.net.example.com"))
        assertFalse(BridgeLogic.isTailscaleHost("example.com"))
    }

    @Test fun plainHttpAndWsOnlyOverTailscale() {
        assertNull(BridgeLogic.urlRefusal("http://100.64.1.2:7890/token"))
        assertNull(BridgeLogic.urlRefusal("ws://100.64.1.2:7880"))
        assertNull(BridgeLogic.urlRefusal("http://voice.tail1234.ts.net:7890/token"))
        assertNotNull(BridgeLogic.urlRefusal("http://192.168.1.10:7890/token"))
        assertNotNull(BridgeLogic.urlRefusal("ws://voice.example.com:7880"))
        assertNotNull(BridgeLogic.urlRefusal("http://100.64.1.2.example.com/token"))
        assertNotNull(BridgeLogic.urlRefusal("http://100.64.1.2@example.com/token")) // the host is example.com
    }

    @Test fun secureSchemesAreAlwaysAllowed() {
        assertNull(BridgeLogic.urlRefusal("https://voice.example.com/token"))
        assertNull(BridgeLogic.urlRefusal("wss://voice.example.com"))
    }

    @Test fun otherUrlsAreRefused() {
        assertNotNull(BridgeLogic.urlRefusal(""))
        assertNotNull(BridgeLogic.urlRefusal("ftp://100.64.1.2/"))
        assertNotNull(BridgeLogic.urlRefusal("100.64.1.2:7890/token"))
        assertNotNull(BridgeLogic.urlRefusal("not a url"))
    }

    private fun parse(json: String) = BridgeLogic.parseMessage(json.toByteArray())

    @Test fun parsesEachMessageType() {
        assertEquals(BridgeMessage.Ready, parse("""{"type":"ready"}"""))
        assertEquals(BridgeMessage.Flush, parse("""{"type":"flush"}"""))
        assertEquals(BridgeMessage.Hangup("goodbye"), parse("""{"type":"hangup","reason":"goodbye"}"""))
        assertEquals(BridgeMessage.Hangup("silence"), parse("""{"type":"hangup","reason":"silence"}"""))
        assertEquals(BridgeMessage.Line("caller", "Hi, it's Ravi"), parse("""{"type":"line","role":"caller","text":"Hi, it's Ravi"}"""))
        assertEquals(BridgeMessage.Line("ai", "Hello"), parse("""{"type":"line","role":"ai","text":"Hello"}"""))
        assertEquals(BridgeMessage.Summary("Caller: Ravi"), parse("""{"type":"summary","text":"Caller: Ravi"}"""))
    }

    @Test fun ignoresUnknownAndMalformedMessages() {
        assertNull(parse("""{"type":"something_new","x":1}"""))
        assertNull(parse("""{"type":"line","role":"robot","text":"x"}"""))
        assertNull(parse("""{"type":"summary","text":" "}"""))
        assertNull(parse("""{"no_type":true}"""))
        assertNull(parse("not json"))
        assertNull(parse(""))
    }

    @Test fun parsesUtf8Text() {
        assertEquals(BridgeMessage.Line("caller", "नमस्ते café"), parse("""{"type":"line","role":"caller","text":"नमस्ते café"}"""))
    }

    @Test fun tokenBodyHasOwnerAndContact() {
        val body = org.json.JSONObject(BridgeLogic.tokenBody("Varun", "Ravi Kumar"))
        assertEquals("Varun", body.getString("owner"))
        assertEquals("Ravi Kumar", body.getString("contact"))
        assertTrue(org.json.JSONObject(BridgeLogic.tokenBody("Varun", null)).isNull("contact"))
        assertEquals(64, org.json.JSONObject(BridgeLogic.tokenBody("a".repeat(100), null)).getString("owner").length)
    }

    @Test fun dataMessagesCarryTheirType() {
        assertEquals("answered", org.json.JSONObject(String(BridgeLogic.message("answered"))).getString("type"))
    }

    private fun le(vararg samples: Int): ByteArray = BridgeLogic.toLittleEndian(ShortArray(samples.size) { samples[it].toShort() })

    @Test fun downsamples48kTo16kByAveraging() {
        val out = BridgeLogic.toMono16k(le(3, 3, 3, 6, 6, 6, -9, -9, -9), 18, channels = 1, rate = 48000)
        assertArrayEquals(shortArrayOf(3, 6, -9), out)
    }

    @Test fun mixesStereoDown() {
        val out = BridgeLogic.toMono16k(le(10, 20, 10, 20, 10, 20), 12, channels = 2, rate = 16000)
        assertArrayEquals(shortArrayOf(15, 15, 15), out)
    }

    @Test fun upsamplesNarrowbandToo() {
        val out = BridgeLogic.toMono16k(le(100, 200), 4, channels = 1, rate = 8000)
        assertEquals(4, out.size)
    }

    @Test fun tenMillisecondsOf48kIsOneHundredSixtySamples() {
        assertEquals(160, BridgeLogic.toMono16k(ByteArray(480 * 2), 960, 1, 48000).size)
    }

    @Test fun from16kInterpolatesAndPads() {
        assertArrayEquals(shortArrayOf(1, 2, 3), BridgeLogic.from16k(shortArrayOf(1, 2, 3), 16000, 3))
        val up = BridgeLogic.from16k(shortArrayOf(0, 30), 48000, 6)
        assertEquals(6, up.size)
        assertEquals(10, up[1].toInt())
        assertEquals(20, up[2].toInt())
        assertArrayEquals(shortArrayOf(0, 0, 0), BridgeLogic.from16k(ShortArray(0), 16000, 3))
    }

    @Test fun feedWaitsToPrimeThenServesInOrder() {
        val feed = CallerFeed(maxSamples = 100, primeSamples = 20)
        feed.write(ShortArray(10) { 1 })
        assertArrayEquals(ShortArray(10), feed.read(10)) // not primed: silence, audio is kept
        feed.write(ShortArray(10) { (it + 2).toShort() })
        assertArrayEquals(ShortArray(10) { 1 }, feed.read(10))
        assertArrayEquals(ShortArray(10) { (it + 2).toShort() }, feed.read(10))
        assertArrayEquals(ShortArray(10), feed.read(10)) // ran dry: silence
    }

    @Test fun feedDropsOldestWhenFull() {
        val feed = CallerFeed(maxSamples = 10, primeSamples = 1)
        feed.write(ShortArray(10) { it.toShort() })
        feed.write(shortArrayOf(100, 101))
        assertArrayEquals(shortArrayOf(2, 3, 4, 5, 6, 7, 8, 9, 100, 101), feed.read(10))
    }

    @Test fun feedRebuffersAfterRunningDry() {
        val feed = CallerFeed(maxSamples = 100, primeSamples = 20)
        feed.write(ShortArray(20) { 5 })
        feed.read(20)
        feed.read(10) // dry: back to priming
        feed.write(ShortArray(10) { 7 })
        assertArrayEquals(ShortArray(10), feed.read(10)) // waits for 20 again
    }

    @Test fun gateKeepsSpeechAndAShortTailThenDropsSilence() {
        val gate = SilenceGate(hangoverSamples = 300)
        val speech = ShortArray(160) { 1000 }
        val silence = ShortArray(160)
        assertFalse(gate.accept(silence)) // nothing yet
        assertTrue(gate.accept(speech))
        assertTrue(gate.accept(silence)) // 160 quiet
        assertFalse(gate.accept(silence)) // 320 quiet: over the hangover
        assertFalse(gate.accept(silence))
        assertTrue(gate.accept(speech))
    }
}
