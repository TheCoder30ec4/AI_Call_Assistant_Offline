package app.offlinevoice.callprobe

import android.content.Context
import android.media.AudioAttributes
import io.livekit.android.AudioOptions
import io.livekit.android.AudioType
import io.livekit.android.LiveKit
import io.livekit.android.LiveKitOverrides
import io.livekit.android.audio.NoAudioHandler
import io.livekit.android.events.RoomEvent
import io.livekit.android.room.Room
import io.livekit.android.room.participant.AudioTrackPublishOptions
import io.livekit.android.room.track.LocalAudioTrackOptions
import io.livekit.android.room.track.RemoteAudioTrack
import io.livekit.android.room.track.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import livekit.org.webrtc.AudioTrackSink
import livekit.org.webrtc.audio.JavaAudioDeviceModule
import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.LockSupport
import kotlin.math.roundToInt

/** One message from the voice server (server/CONTRACT.md section 3). */
sealed interface BridgeMessage {
    object Ready : BridgeMessage
    data class Line(val role: String, val text: String) : BridgeMessage
    object Flush : BridgeMessage
    data class Hangup(val reason: String) : BridgeMessage
    data class Summary(val text: String) : BridgeMessage
}

/** The parts of the bridge that need no Android or LiveKit classes, so host unit tests can run them. */
object BridgeLogic {
    const val MAX_NAME = 64
    const val TOPIC = "call"
    private val ipv4 = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")

    /** Tailscale hands out 100.64.0.0/10 (100.64.0.0 to 100.127.255.255), and names its machines *.ts.net. */
    fun isTailscaleHost(host: String): Boolean {
        val name = host.trimEnd('.').lowercase()
        if (name.endsWith(".ts.net") && name.length > ".ts.net".length) return true
        val match = ipv4.matchEntire(name) ?: return false
        val octets = match.groupValues.drop(1)
        // "064" and friends are refused: some resolvers read a leading zero as octal.
        if (octets.any { it.length > 1 && it.startsWith("0") || it.toInt() > 255 }) return false
        return octets[0].toInt() == 100 && octets[1].toInt() in 64..127
    }

    /** Null if [url] may be used, else why not. https/wss always; http/ws only for Tailscale hosts. */
    fun urlRefusal(url: String): String? {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return "the server address is not a valid URL"
        val host = uri.host ?: return "the server address has no host"
        return when (uri.scheme?.lowercase()) {
            "https", "wss" -> null
            "http", "ws" ->
                if (isTailscaleHost(host)) null
                else "plain http/ws is only allowed for Tailscale addresses (100.64.0.0/10 or *.ts.net)"
            else -> "the server address must start with https://, wss://, or http:// and ws:// over Tailscale"
        }
    }

    /** Null for anything unknown or malformed: unknown types are ignored (section 3). */
    fun parseMessage(data: ByteArray): BridgeMessage? = runCatching {
        val json = JSONObject(String(data, Charsets.UTF_8))
        when (json.optString("type")) {
            "ready" -> BridgeMessage.Ready
            "flush" -> BridgeMessage.Flush
            "line" -> {
                val role = json.optString("role")
                val text = json.optString("text")
                if (role != "caller" && role != "ai") null else BridgeMessage.Line(role, text)
            }
            "hangup" -> BridgeMessage.Hangup(json.optString("reason"))
            "summary" -> json.optString("text").takeIf(String::isNotBlank)?.let(BridgeMessage::Summary)
            else -> null
        }
    }.getOrNull()

    fun message(type: String): ByteArray = JSONObject().put("type", type).toString().toByteArray(Charsets.UTF_8)

    /** The token request body (section 1). A null contact is sent as JSON null. */
    fun tokenBody(owner: String, contact: String?): String = JSONObject()
        .put("owner", owner.take(MAX_NAME))
        .put("contact", contact?.take(MAX_NAME) ?: JSONObject.NULL)
        .toString()

    /**
     * Interleaved little-endian PCM16 at [rate] to mono 16 kHz. Each output sample is the mean of the input
     * samples it covers, which also low-passes a 48 kHz source before it is cut to 16 kHz.
     */
    // ponytail: stateless per call, so a rate that is not a whole multiple of 16 kHz is off by a sample now
    // and then at chunk edges. The agent sends 48 kHz (3:1), which is exact.
    fun toMono16k(pcm: ByteArray, length: Int, channels: Int, rate: Int): ShortArray {
        val frames = length / (2 * channels)
        val outCount = (frames.toLong() * 16000 / rate).toInt()
        val out = ShortArray(outCount)
        for (i in 0 until outCount) {
            val from = (i.toLong() * rate / 16000).toInt()
            val end = maxOf(from + 1, ((i + 1).toLong() * rate / 16000).toInt()).coerceAtMost(frames)
            var sum = 0L
            for (frame in from until end) for (channel in 0 until channels) {
                val at = (frame * channels + channel) * 2
                sum += ((pcm[at + 1].toInt() shl 8) or (pcm[at].toInt() and 0xff)).toShort().toInt()
            }
            val count = (end - from) * channels
            out[i] = if (count > 0) (sum / count).toInt().toShort() else 0
        }
        return out
    }

    /** [src], 16 kHz mono, as [frames] frames at [rate], by linear interpolation. Short input is padded with silence. */
    fun from16k(src: ShortArray, rate: Int, frames: Int): ShortArray {
        if (rate == 16000 && src.size == frames) return src
        val out = ShortArray(frames)
        for (i in 0 until frames) {
            val pos = i * 16000.0 / rate
            val index = pos.toInt()
            if (index >= src.size) break
            val next = if (index + 1 < src.size) src[index + 1].toInt() else src[index].toInt()
            out[i] = (src[index] + (next - src[index]) * (pos - index)).roundToInt().toShort()
        }
        return out
    }

    fun toLittleEndian(samples: ShortArray): ByteArray {
        val out = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        out.asShortBuffer().put(samples)
        return out.array()
    }
}

/**
 * Small jitter buffer between the caller-audio pipe (20 ms frames) and the SDK's 10 ms pulls. It waits for
 * [primeSamples] before it starts serving, serves silence if it runs dry, and drops its oldest audio past
 * [maxSamples], so delay stays bounded.
 */
class CallerFeed(private val maxSamples: Int, private val primeSamples: Int) {
    private val ring = ShortArray(maxSamples)
    private var head = 0
    private var size = 0
    private var primed = false

    @Synchronized
    fun write(samples: ShortArray) {
        for (sample in samples) {
            if (size == maxSamples) { // Full: forget the oldest sample.
                head = (head + 1) % maxSamples
                size--
            }
            ring[(head + size) % maxSamples] = sample
            size++
        }
    }

    /** Exactly [count] samples; silence while priming or when there is not enough. */
    @Synchronized
    fun read(count: Int): ShortArray {
        val out = ShortArray(count)
        if (!primed && size >= primeSamples) primed = true
        if (!primed) return out
        if (size < count) {
            primed = false
            return out
        }
        for (i in 0 until count) out[i] = ring[(head + i) % maxSamples]
        head = (head + count) % maxSamples
        size -= count
        return out
    }

    @Synchronized
    fun clear() {
        head = 0
        size = 0
        primed = false
    }
}

/**
 * Passes speech and about [hangoverSamples] after it, and drops longer stretches of silence. The SDK
 * hands over a frame every 10 ms whether or not the agent is talking; without this the helper's queue
 * would never empty and isSpeaking would never go false.
 */
class SilenceGate(private val hangoverSamples: Int, private val threshold: Int = 16) {
    private var quiet = hangoverSamples

    /** True if this chunk should be played. */
    fun accept(samples: ShortArray): Boolean {
        val loud = samples.any { kotlin.math.abs(it.toInt()) > threshold }
        if (loud) quiet = 0 else quiet += samples.size
        return quiet <= hangoverSamples
    }

    fun reset() {
        quiet = hangoverSamples
    }
}

/**
 * The phone side of server/CONTRACT.md: carries one call's audio to the LiveKit voice agent and back.
 *
 * Audio constraints, and how this class meets them (LiveKit Android SDK 2.30.0):
 *  - The SDK never touches AudioManager mode or routing: [NoAudioHandler] replaces its AudioSwitchHandler,
 *    the audio type is MODE_NORMAL media, and the "communication mode workaround" is disabled.
 *  - The published track's content is our PCM, never the microphone. We supply the audio device module
 *    ourselves and call JavaAudioDeviceModule.setAudioRecordEnabled(false), which means no AudioRecord is
 *    ever created. The capture thread then asks our AudioBufferCallback to fill each 10 ms buffer, and we
 *    fill it from the helper's caller stream (zeros until the call is answered). The track is created with
 *    echo cancellation, noise suppression, gain control and high-pass off.
 *  - The agent's audio is read through an AudioTrackSink on the remote track and sent to the helper. The
 *    module's speaker is muted (setSpeakerMute(true)), so nothing is audible on the handset: it only writes
 *    silence to an AudioTrack with media attributes. The sink still gets the audio, because it is fed when
 *    WebRTC pulls playout data, before the mute is applied.
 */
class LiveKitBridge private constructor(app: Context, private val tokenUrl: String, private val secret: String) {
    companion object {
        private const val TOKEN_TIMEOUT_MS = 3000
        private const val RECONNECT_GRACE_MS = 3000L
        private const val HANGUP_MAX_WAIT_MS = 8000L
        private const val LOST_SUMMARY = "Call ended: connection to the voice server was lost."
        private const val ENDED_SUMMARY = "The voice server handled this call. The transcript has what was said."
        private const val CAPTURE_RATE = 16000
        private const val FLUSH_MUTE_MS = 120L

        /** Null when the bridge is off: both settings blank (exactly v1.1.0), or a setting is unusable. */
        fun createOrNull(app: Context): LiveKitBridge? {
            val url = BuildConfig.VOICE_SERVER_TOKEN_URL
            val secret = BuildConfig.VOICE_SERVER_SECRET
            if (url.isBlank() && secret.isBlank()) return null
            val problem = when {
                url.isBlank() -> "the token URL is not set"
                secret.isBlank() -> "the secret is not set"
                else -> BridgeLogic.urlRefusal(url)
            }
            if (problem != null) {
                Probe.log("voice server off: $problem")
                return null
            }
            return LiveKitBridge(app, url.trim(), secret)
        }
    }

    private class Grant(val url: String, val token: String)

    private val app = app.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val closing = AtomicBoolean(false)
    private var prepareJob: Job? = null
    private var lostJob: Job? = null
    private var room: Room? = null
    private var module: JavaAudioDeviceModule? = null

    @Volatile private var connected = false
    @Volatile private var agentReady = false
    @Volatile private var live = false
    @Volatile private var hangingUp = false
    @Volatile private var shell: IShellProbe? = null
    @Volatile private var record: CallRecord? = null
    @Volatile private var muteUntil = 0L
    @Volatile private var summaryWritten = false

    /** True once the agent has said it is listening, so the call can be answered through the bridge. */
    val isReady: Boolean get() = agentReady && connected && !closing.get()

    // Caller audio: 16 kHz from the helper, served to the SDK in 10 ms pulls.
    private val feed = CallerFeed(maxSamples = CAPTURE_RATE / 5, primeSamples = CAPTURE_RATE / 50)
    private var nextPullNs = 0L
    private var loggedFormat = false

    // Agent audio: from the SDK's sink, to the helper.
    private val gate = SilenceGate(hangoverSamples = CAPTURE_RATE * 3 / 10)
    private val pending = ShortArray(CAPTURE_RATE / 10) // At most 100 ms per chunk sent.
    private var pendingCount = 0
    private val outgoing = LinkedBlockingQueue<ByteArray>(64)
    private var pumpThread: Thread? = null
    private var senderThread: Thread? = null

    /** Called while the phone rings: gets a token, joins the room and publishes the silent `caller` track. */
    fun prepare(contact: String?) {
        prepareJob = scope.launch {
            try {
                val grant = withContext(Dispatchers.IO) { requestToken(contact) } ?: return@launch
                if (closing.get()) return@launch
                connect(grant)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Probe.log("voice server unavailable: ${t.javaClass.simpleName}")
                close(sendEnded = false)
            }
        }
    }

    private fun requestToken(contact: String?): Grant? {
        val owner = Probe.ownerName.trim()
        if (owner.isEmpty()) {
            Probe.log("voice server not used: the owner name is not set")
            return null
        }
        var result: Grant? = null
        var failure: String? = null
        val connection = URL(tokenUrl).openConnection() as HttpURLConnection
        connection.instanceFollowRedirects = false // The secret must only ever go to the configured server.
        // A hard 3 s for the whole request: the watchdog closes the socket if a read hangs.
        val worker = Thread({
            try {
                connection.connectTimeout = TOKEN_TIMEOUT_MS
                connection.readTimeout = TOKEN_TIMEOUT_MS
                connection.requestMethod = "POST"
                connection.setRequestProperty("Authorization", "Bearer $secret")
                connection.setRequestProperty("Content-Type", "application/json")
                connection.doOutput = true
                connection.outputStream.use { it.write(BridgeLogic.tokenBody(owner, contact).toByteArray(Charsets.UTF_8)) }
                if (connection.responseCode != 200) {
                    failure = "token request returned ${connection.responseCode}"
                } else {
                    val json = JSONObject(connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
                    val url = json.getString("url")
                    val token = json.getString("token")
                    val refusal = BridgeLogic.urlRefusal(url)
                    if (refusal != null) failure = "server returned an unusable room address: $refusal"
                    else result = Grant(url, token)
                }
            } catch (t: Throwable) {
                failure = "token request failed: ${t.javaClass.simpleName}"
            }
        }, "voice-token")
        worker.start()
        worker.join(TOKEN_TIMEOUT_MS.toLong())
        if (worker.isAlive) {
            connection.disconnect()
            failure = "token request timed out"
        }
        if (result == null) Probe.log("voice server not used: $failure")
        return result
    }

    private suspend fun connect(grant: Grant) {
        val audioModule = JavaAudioDeviceModule.builder(app)
            .setInputSampleRate(CAPTURE_RATE)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setAudioBufferCallback(captureCallback)
            // Only the silent AudioTrack uses this; media attributes keep it out of the call's route.
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
            )
            .createAudioDeviceModule()
        module = audioModule
        audioModule.setAudioRecordEnabled(false) // No AudioRecord, so the microphone is never opened.
        audioModule.setSpeakerMute(true) // The agent's audio is read by the sink, never heard.

        val newRoom = LiveKit.create(
            app,
            overrides = LiveKitOverrides(
                audioOptions = AudioOptions(
                    audioOutputType = AudioType.MediaAudioType(),
                    audioHandler = NoAudioHandler(),
                    audioDeviceModule = audioModule,
                    disableCommunicationModeWorkaround = true,
                    disableAudioPrewarming = true,
                ),
            ),
        )
        room = newRoom
        scope.launch(start = CoroutineStart.UNDISPATCHED) { newRoom.events.events.collect { onEvent(it) } }
        newRoom.connect(grant.url, grant.token)
        val track = newRoom.localParticipant.createAudioTrack(
            "caller",
            LocalAudioTrackOptions(
                noiseSuppression = false,
                echoCancellation = false,
                autoGainControl = false,
                highPassFilter = false,
                typingNoiseDetection = false,
            ),
        )
        track.applyOptions(LocalAudioTrackOptions(false, false, false, false, false))
            .onFailure { Probe.log("voice track options not applied: ${it.javaClass.simpleName}") }
        val published = newRoom.localParticipant.publishAudioTrack(
            track,
            AudioTrackPublishOptions(name = "caller", dtx = false, red = false, source = Track.Source.MICROPHONE),
        )
        check(published) { "caller track was not published" }
        connected = true
        Probe.log("voice server connected, waiting for the agent")
    }

    /** Fills each 10 ms capture buffer from the caller feed. Runs on the SDK's capture thread, which it also paces. */
    private val captureCallback = JavaAudioDeviceModule.AudioBufferCallback { buffer, _, channelCount, sampleRate, _, _ ->
        pace()
        val frames = buffer.capacity() / (2 * channelCount)
        val pulled = if (live) feed.read(frames * CAPTURE_RATE / sampleRate) else ShortArray(0)
        val samples = BridgeLogic.from16k(pulled, sampleRate, frames)
        if (!loggedFormat) {
            loggedFormat = true
            Probe.log("voice capture format: $sampleRate Hz, $channelCount ch, ${buffer.capacity()} bytes per pull")
        }
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        for (frame in 0 until frames) for (channel in 0 until channelCount) buffer.putShort((frame * channelCount + channel) * 2, samples[frame])
        0L
    }

    /** With no AudioRecord to block on, the capture loop would spin; this holds it to one buffer per 10 ms. */
    private fun pace() {
        val periodNs = 10_000_000L
        val now = System.nanoTime()
        if (nextPullNs == 0L || now - nextPullNs > 100_000_000L) nextPullNs = now
        nextPullNs += periodNs
        while (true) {
            val wait = nextPullNs - System.nanoTime()
            if (wait <= 0) break
            LockSupport.parkNanos(wait)
        }
    }

    private fun onEvent(event: RoomEvent) {
        when (event) {
            is RoomEvent.DataReceived -> if (event.topic == BridgeLogic.TOPIC) {
                BridgeLogic.parseMessage(event.data)?.let(::onMessage)
            }
            is RoomEvent.TrackSubscribed -> (event.track as? RemoteAudioTrack)?.addSink(sink)
            is RoomEvent.Reconnecting -> onLinkTrouble(final = false)
            is RoomEvent.Reconnected -> {
                lostJob?.cancel()
                lostJob = null
            }
            is RoomEvent.Disconnected -> onLinkTrouble(final = true)
            else -> {}
        }
    }

    private fun onMessage(message: BridgeMessage) {
        when (message) {
            BridgeMessage.Ready -> {
                agentReady = true
                Probe.log("voice agent ready")
            }
            is BridgeMessage.Line -> record?.add(if (message.role == "caller") "Caller" else "AI", message.text)
            BridgeMessage.Flush -> flush()
            is BridgeMessage.Hangup -> hangUpAfterSpeech()
            is BridgeMessage.Summary -> record?.summary = message.text
        }
    }

    private fun onLinkTrouble(final: Boolean) {
        if (closing.get()) return
        if (!live) {
            agentReady = false // Not answered yet: the call falls back to the on-device AI.
            if (final) connected = false
            return
        }
        if (lostJob?.isActive == true && !final) return
        lostJob?.cancel()
        lostJob = scope.launch {
            if (!final) delay(RECONNECT_GRACE_MS)
            if (closing.get()) return@launch
            Probe.log("voice server connection lost; hanging up")
            record?.let { if (it.summary == null) it.summary = LOST_SUMMARY }
            record?.let(Probe::notifySummary)
            summaryWritten = true
            Probe.hangUp()
        }
    }

    private fun flush() {
        muteUntil = System.currentTimeMillis() + FLUSH_MUTE_MS
        synchronized(pending) { pendingCount = 0 }
        gate.reset()
        outgoing.clear()
        Probe.worker.execute { runCatching { shell?.stopSpeaking() } }
    }

    private fun hangUpAfterSpeech() {
        if (hangingUp) return
        hangingUp = true
        scope.launch {
            // The last words may still be on their way from the server.
            delay(400)
            val deadline = System.currentTimeMillis() + HANGUP_MAX_WAIT_MS
            while (System.currentTimeMillis() < deadline && (outgoing.isNotEmpty() || isSpeaking())) delay(100)
            Probe.log("voice agent ended the call")
            Probe.hangUp()
        }
    }

    private suspend fun isSpeaking(): Boolean = withContext(Dispatchers.IO) { runCatching { shell?.isSpeaking == true }.getOrDefault(false) }

    /** Reads the agent's audio on the SDK's playout thread: copy, convert, and hand off. Never blocks it. */
    private val sink = AudioTrackSink { data, bitsPerSample, sampleRate, channels, frames, _ ->
        if (!live || bitsPerSample != 16 || System.currentTimeMillis() < muteUntil) return@AudioTrackSink
        val bytes = ByteArray(frames * channels * 2)
        val source = data.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        source.get(bytes, 0, minOf(bytes.size, source.remaining()))
        val samples = BridgeLogic.toMono16k(bytes, bytes.size, channels, sampleRate)
        if (!gate.accept(samples)) return@AudioTrackSink
        synchronized(pending) {
            for (sample in samples) {
                pending[pendingCount++] = sample
                if (pendingCount == pending.size) emit()
            }
            if (pendingCount >= CAPTURE_RATE / 50) emit() // 20 ms or more.
        }
    }

    private fun emit() {
        val chunk = BridgeLogic.toLittleEndian(pending.copyOf(pendingCount))
        pendingCount = 0
        // If the helper cannot keep up, the oldest waiting audio goes (the helper also caps its own queue).
        while (!outgoing.offer(chunk)) outgoing.poll()
    }

    /**
     * The call was answered and the helper's audio is open. Starts feeding the caller's voice to the agent and
     * the agent's voice to the call, and tells the agent. Throws if it cannot, so the caller can fall back.
     */
    fun begin(shell: IShellProbe, call: CallRecord) {
        check(isReady) { "the voice server is not ready" }
        this.shell = shell
        record = call
        val stream = shell.openCallerStream()
        pumpThread = Thread({
            try {
                DataInputStream(android.os.ParcelFileDescriptor.AutoCloseInputStream(stream)).use { input ->
                    val frame = ByteArray(640) // 20 ms at 16 kHz.
                    while (!closing.get()) {
                        input.readFully(frame)
                        feed.write(Audio.bytesToShorts(frame))
                    }
                }
            } catch (_: EOFException) {
                // The call ended.
            } catch (t: Throwable) {
                if (!closing.get()) Probe.log("caller audio pipe stopped: ${t.javaClass.simpleName}")
            }
        }, "voice-caller-pump").apply { isDaemon = true }
        senderThread = Thread({
            try {
                while (!closing.get()) {
                    val chunk = outgoing.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    shell.playStream(chunk)
                }
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                if (!closing.get()) Probe.log("agent audio send stopped: ${t.javaClass.simpleName}")
            }
        }, "voice-agent-sender").apply { isDaemon = true }
        feed.clear()
        outgoing.clear()
        gate.reset()
        live = true
        pumpThread?.start()
        senderThread?.start()
        send("answered")
        Probe.log("voice server call started")
    }

    private fun send(type: String) {
        val current = room ?: return
        scope.launch {
            current.localParticipant.publishData(BridgeLogic.message(type), topic = BridgeLogic.TOPIC)
                .onFailure { Probe.log("voice server message $type failed") }
        }
    }

    /** The call ended (or was never answered by the AI): tells the agent, leaves the room and frees everything. */
    fun close(sendEnded: Boolean = true) {
        if (!closing.compareAndSet(false, true)) return
        val answered = live
        live = false
        val call = record
        record = null
        if (answered && call != null && !summaryWritten) {
            if (call.summary == null) call.summary = ENDED_SUMMARY
            Probe.notifySummary(call)
        }
        pumpThread?.interrupt()
        senderThread?.interrupt()
        CoroutineScope(Dispatchers.Main).launch {
            try {
                prepareJob?.cancelAndJoin()
                lostJob?.cancel()
                val current = room
                if (sendEnded && connected && current != null) {
                    withTimeoutOrNull(1500) {
                        current.localParticipant.publishData(BridgeLogic.message("ended"), topic = BridgeLogic.TOPIC)
                        delay(150) // Lets the packet leave before the connection closes.
                    }
                }
                runCatching { current?.release() }
                runCatching { module?.release() }
                Probe.log("voice server left")
            } finally {
                connected = false
                agentReady = false
                scope.cancel()
            }
        }
    }
}
