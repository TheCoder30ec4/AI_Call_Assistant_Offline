package app.offlinevoice.callprobe

import android.os.ParcelFileDescriptor
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlin.concurrent.thread

/**
 * The AI unit: hear the caller, understand them, reply in speech. By default everything runs on
 * the phone. With Online mode on (and a Groq key in the build, and a working network) a call uses
 * Groq Cloud instead for transcription, replies and voice; the network is touched only then, and
 * any failure falls back to the on-device models.
 *
 * Streaming: the caller's words are transcribed while they speak (shown live), the full text goes
 * to the language model the moment they stop, its reply streams out, and each phrase is spoken as
 * soon as it's complete. One [Chat] lasts the whole call, so it remembers everything said; on
 * device that's one Gemma conversation that never re-reads its instructions.
 */
// ponytail: one turn at a time, and the caller's speech is ignored while the AI talks. Barge-in
// (the caller interrupting) is the next thing to add once replies are fast.
class AiAgent(
    private val modelDir: File,
    private val cacheDir: File,
    ownerName: String,
    /** Google's on-device recognizer for the final transcript; Parakeet is the fallback and live preview. */
    private val google: GoogleAsr? = null,
    /** Groq Cloud client for Online mode; null when this build has no API key. */
    private val groq: Groq? = null,
) {
    private val owner = ownerName.trim()

    /** The caller's name as saved in your contacts, if their number is saved. Set per call. */
    @Volatile private var contact: String? = null

    /** Names the recognizer should expect: you, the caller's contact name, your contacts. */
    @Volatile var bias: List<String> = listOfNotNull(owner.takeIf(String::isNotBlank))

    private lateinit var vad: Vad
    private lateinit var recognizer: OfflineRecognizer
    private lateinit var tts: OfflineTts
    private var ttsRate = 16000
    private lateinit var engine: Engine
    private var speculativeDecoding = true

    /** Runs turns, opening and summary in order, so they never overlap on the conversation. */
    private val worker = Executors.newSingleThreadExecutor()

    /** Transcribes what the caller has said so far, for the live display. */
    private val partialWorker = Executors.newSingleThreadExecutor()
    private val partialRunning = AtomicBoolean(false)

    @Volatile private var chat: Chat? = null

    /** Short spoken acknowledgements ("Okay.", "Got it."), already turned into 16 kHz call audio. */
    @Volatile private var acks: Map<String, ByteArray> = emptyMap()
    @Volatile private var acksFromCloud = false
    private var lastAck: String? = null

    /** A transcript started while the caller was still finishing their sentence; see [EarlyAsr]. */
    private class Early(val seq: Long, val result: java.util.concurrent.Future<Pair<String?, String>>)
    private val earlyWorker = Executors.newSingleThreadExecutor()
    @Volatile private var early: Early? = null

    /** Bumped on every loud window, so a speculative transcript knows whether the caller kept talking. */
    @Volatile private var speechSeq = 0L

    /** An opening line already written and spoken into audio while the phone rang. */
    private class Prepared(val contact: String?, val text: String, val pcm: ByteArray, val at: Long)
    @Volatile private var prepared: Prepared? = null
    private val ttsLock = Any()

    /** Whether the current call uses Groq for speech and replies. Cleared if the network fails mid-call. */
    @Volatile private var online = false
    private val voiceWarned = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    @Volatile private var record: CallRecord? = null
    @Volatile private var active = false
    /** Turns queued or running (opening, replies, nudges). The AI is busy while any are. */
    private val turns = java.util.concurrent.atomic.AtomicInteger(0)
    private val busy: Boolean get() = turns.get() > 0

    /** Bumped each time the caller interrupts. A turn started under an older number has been cut off. */
    @Volatile private var interruptGen = 0
    private var workGen = 0 // The generation the running turn started in; only the worker thread touches it.
    @Volatile private var cutAt = 0L
    @Volatile private var turnStartedAt = 0L
    @Volatile private var closing = false
    private var callerTurns = 0 // Answered caller turns this call; only the worker thread touches it.
    @Volatile private var phraseStart = -1L
    private val playback = PlaybackClock()

    /** Words the caller said that were cut off before we answered; they lead the next message. */
    @Volatile private var pendingWords: String? = null

    private fun cut() = interruptGen != workGen

    /** When the call last went quiet: the opening or a reply finished, or the caller was last heard. */
    @Volatile private var lastActivity = 0L
    @Volatile private var nudged = false
    @Volatile private var hangingUp = false

    /** The caller's words so far in the current sentence, updated as they speak. */
    @Volatile var hearing = ""
        private set

    /** Loads every model. Takes several seconds, so it's done before the call. */
    fun load() {
        val started = now()
        val missing = REQUIRED_FILES.filterNot { File(modelDir, it).exists() }
        check(missing.isEmpty()) { "Model files missing from $modelDir: $missing" }

        vad = Vad(
            assetManager = null,
            config = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = path("silero_vad.onnx"),
                    threshold = 0.5f,
                    minSilenceDuration = END_OF_SPEECH_SECONDS,
                    minSpeechDuration = 0.25f,
                    maxSpeechDuration = MAX_SPEECH_SECONDS,
                ),
                sampleRate = SAMPLE_RATE,
            ),
        )
        recognizer = OfflineRecognizer(
            assetManager = null,
            config = OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = path("parakeet/encoder.int8.onnx"),
                        decoder = path("parakeet/decoder.int8.onnx"),
                        joiner = path("parakeet/joiner.int8.onnx"),
                    ),
                    tokens = path("parakeet/tokens.txt"),
                    modelType = "nemo_transducer",
                    numThreads = 4,
                ),
            ),
        )
        val afterAsr = now()

        // The owner's name may not be in the voice's dictionary (Piper silently drops unknown words),
        // so add a phonetic spelling for it before loading the voice.
        val lexicon = NamePhonemes.lexiconWithName(File(modelDir, "piper/lexicon-en-us.txt"), File(cacheDir, "lexicon.txt"), owner)
        tts = OfflineTts(
            assetManager = null,
            config = OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = path("piper/en_US-hfc_female-medium.onnx"),
                        lexicon = lexicon,
                        tokens = path("piper/tokens.txt"),
                    ),
                    numThreads = 2,
                ),
            ),
        )
        ttsRate = tts.sampleRate() // e.g. 22050 for hfc_female; resampled to the 16 kHz call rate.
        val afterTts = now()

        engine = loadLanguageModel()
        val afterLlm = now()
        warmUp()
        renderAcks(cloud = groq != null && Probe.onlineBlocker() == null)
        Probe.log(
            JSONObject()
                .put("aiLoaded", "gemma4 + parakeet")
                .put("warmUpMs", now() - afterLlm)
                .put("speechMs", afterAsr - started)
                .put("voiceMs", afterTts - afterAsr)
                .put("llmMs", afterLlm - afterTts)
                .put("rssMb", residentMb())
                .toString(),
        )
    }

    /**
     * Turns each acknowledgement into call audio. Groq's voice when [cloud] (fetched once, then kept
     * on disk), otherwise, or if Groq fails, the on-device voice.
     */
    private fun renderAcks(cloud: Boolean) {
        val dir = File(modelDir.parentFile, "acks")
        var allCloud = cloud
        acks = Persona.ACKS.associateWith { text ->
            val file = File(dir, "%08x.pcm".format(text.hashCode()))
            val cached = if (cloud && file.isFile) file.readBytes() else null
            cached ?: runCatching {
                if (!cloud) error("offline")
                Audio.floatsToPcm(groq!!.speak(text)).also { dir.mkdirs(); file.writeBytes(it) }
            }.getOrNull() ?: run {
                allCloud = false
                val samples = synchronized(ttsLock) { tts.generate(text, 0, 1.0f).samples }
                Audio.floatsToPcm(Audio.resample(samples, ttsRate, SAMPLE_RATE))
            }
        }
        acksFromCloud = allCloud
    }

    private fun loadLanguageModel(): Engine {
        val model = path(MODEL_FILE)
        val gpu = runCatching {
            Engine(EngineConfig(modelPath = model, backend = Backend.GPU(), maxNumTokens = MAX_TOKENS, cacheDir = cacheDir.path))
                .also { it.initialize() }
        }
        gpu.getOrNull()?.let { return it }
        Probe.log("GPU unavailable, using CPU: ${gpu.exceptionOrNull()?.message}")
        return Engine(EngineConfig(modelPath = model, backend = Backend.CPU(), maxNumTokens = MAX_TOKENS, cacheDir = cacheDir.path))
            .also { it.initialize() }
    }

    /**
     * The first reply after loading was about 2 seconds slower than the rest, because the GPU sets
     * itself up on first use. Doing one throwaway reply here moves that wait to before the call.
     */
    private fun warmUp() {
        runCatching {
            val scratch = gemmaChat(listOf(Message.model("Hello.")))
            try {
                scratch.send("Say hi.")
                transcribe(FloatArray(SAMPLE_RATE))
                tts.generate("Hi.", 0, 1.0f)
            } finally {
                scratch.close()
            }
        }.onFailure { Probe.log("warm-up failed: ${it.message}") }
    }

    private fun gemmaChat(history: List<Message>) = GemmaChat(newCallConversation(history), history, ::newCallConversation)

    /** One conversation for the whole call. Its instructions are read in as soon as it's created. */
    private fun newCallConversation(history: List<Message>): Conversation {
        fun create(speculative: Boolean) = engine.createConversation(
            ConversationConfig(
                systemInstruction = Contents.of(Persona.systemPrompt(owner, contact)),
                initialMessages = history,
                prefillPrefaceOnInit = true,
                maxOutputToken = MAX_OUTPUT_TOKENS,
                enableSpeculativeDecoding = speculative,
            ),
        )
        if (speculativeDecoding) {
            val result = runCatching { create(true) }
            result.getOrNull()?.let { return it }
            speculativeDecoding = false
            Probe.log("speculative decoding unavailable: ${result.exceptionOrNull()?.message}")
        }
        return create(false)
    }

    /** Begins the conversation on the current call, opening with the AI and recording disclosure. */
    fun startCall(shell: IShellProbe, call: CallRecord, callerContact: String? = null, contactNames: List<String> = emptyList()) {
        val callStarted = now()
        endCall()
        lastAck = null
        record = call
        val blocker = if (groq == null) "no key" else Probe.onlineBlocker()
        online = blocker == null
        voiceWarned.clear()
        Probe.log(JSONObject().put("online", online).apply { blocker?.let { put("reason", it) } }.toString())
        // Opens the TLS connection while the opening line plays, so the first reply doesn't pay for it.
        if (online) thread(name = "groq-warm", isDaemon = true) {
            runCatching { groq?.warmUp() }
            // The acknowledgements were rendered on-device if Online was off at load; upgrade them (they're cached after the first fetch).
            if (!acksFromCloud) runCatching { renderAcks(cloud = true) }
        }
        contact = callerContact?.let(Contacts::spokenName)
        callerTurns = 0
        bias = (listOfNotNull(owner.takeIf(String::isNotBlank), contact) + contactNames).distinct()
        val stream = shell.openCallerStream()
        speakingProbe = { runCatching { shell.isSpeaking }.getOrDefault(false) }
        vad.reset()
        hearing = ""
        active = true
        turns.set(1) // The opening turn.
        lastActivity = now()
        nudged = false
        hangingUp = false
        closing = false
        pendingWords = null
        playback.clear()
        val ready = prepared?.takeIf { it.contact == contact && now() - it.at < PREPARED_MAX_AGE_MS }
        prepared = null
        val opening = ready?.text ?: Persona.opening(owner, contact)
        worker.execute {
            runTurn("opening", shell) {
                try {
                    if (ready != null) play(shell, ready.pcm) else speakTo(shell, opening)
                } catch (_: Interrupted) {
                    // The caller talked over the opening; their words are heard as the next turn.
                }
                Probe.log(JSONObject().put("openingMs", now() - callStarted).put("prepared", ready != null).toString())
                call.add("AI", opening)
                // Built while the opening plays, so the first reply doesn't wait for it.
                val started = now()
                chat = if (online) GroqChat(groq!!, Persona.systemPrompt(owner, contact), opening)
                    else gemmaChat(listOf(Message.model(opening)))
                Probe.log(JSONObject().put("conversationReadyMs", now() - started).put("speculative", speculativeDecoding).toString())
            }
        }
        thread(name = "ai-listen", isDaemon = true) { listen(shell, stream) }
    }

    /**
     * Writes the opening line and turns it into audio while the phone is still ringing, so the caller
     * hears it the moment the AI picks up. Uses Groq's voice when online is usable, else Piper.
     */
    fun prepareOpening(contactName: String?) {
        val saved = contactName?.let(Contacts::spokenName)
        thread(name = "ai-prepare", isDaemon = true) {
            runCatching {
                val text = Persona.opening(owner, saved)
                val cloud = groq != null && Probe.onlineBlocker() == null
                val pcm = java.io.ByteArrayOutputStream()
                voiceStream(text, cloud) { pcm.write(Audio.floatsToPcm(it)) }
                prepared = Prepared(saved, text, pcm.toByteArray(), now())
            }.onFailure { Probe.log("opening not prepared: ${it.javaClass.simpleName}: ${it.message}") }
        }
    }

    /** Ends the call: stops listening, then writes the summary from the whole conversation. */
    fun endCall() {
        val call = record ?: return
        record = null
        active = false
        hearing = ""
        speakingProbe = null
        google?.reset()
        val knownAs = contact
        runCatching { chat?.cancel() }
        worker.execute {
            var ending = chat
            chat = null
            try {
                if (ending != null && call.callerSpoke()) {
                    val started = now()
                    val request = Persona.summaryRequest(owner, knownAs)
                    val written = try {
                        ending.send(request)
                    } catch (e: IOException) {
                        // Network dropped before the summary: the on-device model has the whole call too.
                        val groqChat = ending as? GroqChat ?: throw e
                        Probe.log("groq summary failed, using gemma: ${e.message}")
                        ending = gemmaChat(groqChat.transcript())
                        ending.send(request)
                    }
                    call.summary = written.trim().ifBlank { "No summary was produced." }
                    Probe.log(JSONObject().put("summaryMs", now() - started).toString())
                } else {
                    call.summary = "The caller didn't say anything."
                }
            } catch (t: Throwable) {
                call.summary = "Summary failed: ${t.message}"
            } finally {
                runCatching { ending?.close() }
                Probe.notifySummary(call)
            }
        }
    }

    private fun listen(shell: IShellProbe, stream: ParcelFileDescriptor) {
        val bytes = ByteArray(640)
        val window = FloatArray(VAD_WINDOW)
        var fill = 0
        val sentence = FloatBuffer()
        var windowsSincePartial = 0
        var peak = 0f
        var quietWindows = 0
        var loudMs = 0
        var bargedIn = false
        try {
            ParcelFileDescriptor.AutoCloseInputStream(stream).use { input ->
                while (active) {
                    val count = input.read(bytes)
                    if (count <= 0) break
                    // The caller is heard even while the AI talks or thinks, so they can interrupt.
                    if (!busy && !hangingUp) {
                        when (Silence.action(now() - lastActivity, nudged)) {
                            Silence.Action.NUDGE -> {
                                turns.incrementAndGet()
                                nudged = true
                                worker.execute { runTurn("nudge", shell) { speakAside(shell, NUDGE) } }
                            }
                            Silence.Action.HANG_UP -> {
                                turns.incrementAndGet()
                                hangingUp = true
                                worker.execute {
                                    runTurn("silence hang-up", shell) {
                                        speakAside(shell, "I'll let ${owner.ifBlank { "the owner" }} know you called. Goodbye!")
                                        Probe.log("caller silent; hanging up")
                                        awaitSpeechDone()
                                        Probe.hangUp()
                                    }
                                }
                            }
                            Silence.Action.NONE -> {}
                        }
                    }
                    var i = 0
                    while (i + 1 < count) {
                        val sample = (bytes[i + 1].toInt() shl 8) or (bytes[i].toInt() and 0xff)
                        window[fill++] = sample.toShort() / 32768f
                        i += 2
                        if (fill < VAD_WINDOW) continue
                        fill = 0
                        vad.acceptWaveform(window)
                        if (vad.isSpeechDetected()) {
                            lastActivity = now()
                            nudged = false
                            sentence.add(window)
                            val level = rms(window)
                            if (level >= maxOf(QUIET_LEVEL_FLOOR, peak * QUIET_LEVEL_RATIO)) {
                                peak = maxOf(peak, level)
                                quietWindows = 0
                                speechSeq++
                                loudMs += WINDOW_MS
                                if (busy && !bargedIn && BargeIn.shouldInterrupt(loudMs.toLong(), hangingUp || closing)) {
                                    bargedIn = true
                                    bargeIn(shell)
                                }
                            } else if (++quietWindows == EARLY_ASR_WINDOWS && online && groq != null) {
                                // The caller has paused: start transcribing now, and keep the result only if they stay quiet.
                                val soFar = sentence.copy()
                                early = Early(speechSeq, earlyWorker.submit<Pair<String?, String>> {
                                    val note = JSONObject()
                                    transcribeFinal(soFar, note) to note.optString("asr")
                                })
                            }
                            if (++windowsSincePartial >= PARTIAL_EVERY_WINDOWS) {
                                windowsSincePartial = 0
                                showPartial(sentence.copy())
                            }
                        } else {
                            loudMs = 0
                        }
                        while (!vad.empty()) {
                            val speech = vad.front().samples
                            vad.pop()
                            sentence.clear()
                            peak = 0f
                            quietWindows = 0
                            loudMs = 0
                            val ready = early?.takeIf { EarlyAsr.usable(it.seq, speechSeq) }
                            early = null
                            val interrupting = bargedIn
                            bargedIn = false
                            // While the AI is mid-turn, only a sentence that interrupted it becomes a turn; other noise is dropped.
                            if (!busy || interrupting) {
                                turns.incrementAndGet()
                                worker.execute { runTurn("turn", shell) { answer(shell, speech, ready) } }
                            }
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            if (active) Probe.log("listening stopped: ${t.message}")
        }
        Probe.log("listening ended")
    }

    /** The caller started talking over the AI: silence it at once and cancel what it was about to say. */
    private fun bargeIn(shell: IShellProbe) {
        interruptGen++
        cutAt = now()
        runCatching { shell.stopSpeaking() }.onFailure { Probe.log("stop speaking failed: ${it.message}") }
        playback.clear()
        runCatching { chat?.cancel() }
        lastActivity = now()
        Probe.log(JSONObject().put("bargeIn", true).put("afterMs", now() - turnStartedAt).toString())
    }

    /** Transcribes the sentence so far in the background, skipping if the last one is still running. */
    private fun showPartial(soFar: FloatArray) {
        if (!partialRunning.compareAndSet(false, true)) return
        partialWorker.execute {
            try {
                if (active && !busy) transcribe(soFar)?.let { hearing = it }
            } catch (_: Throwable) {
                // The final transcript is what counts; a failed preview is just skipped.
            } finally {
                partialRunning.set(false)
            }
        }
    }

    /** Runs one turn and always returns to listening, so an error can't leave the AI deaf. */
    private fun runTurn(name: String, shell: IShellProbe, body: () -> Unit) {
        workGen = interruptGen
        turnStartedAt = now()
        try {
            if (active) body()
            if (active) awaitSilence(shell)
        } catch (_: Interrupted) {
            // The caller talked over us; the next turn is already on its way.
        } catch (t: Throwable) {
            if (active) Probe.log("$name failed: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            lastActivity = now()
            turns.updateAndGet { maxOf(0, it - 1) }
        }
    }

    private fun rms(window: FloatArray): Float {
        var sum = 0f
        for (v in window) sum += v * v
        return kotlin.math.sqrt(sum / window.size)
    }

    private fun answer(shell: IShellProbe, speech: FloatArray, ready: Early?) {
        val timing = JSONObject().put("speechSeconds", round(speech.size.toDouble() / SAMPLE_RATE))
        val start = now()
        // Say a quick "Okay." right away, before transcribing, so the caller isn't left in silence.
        var ack: String? = null
        if (!hangingUp && speech.size >= MIN_ACK_SECONDS * SAMPLE_RATE && acks.isNotEmpty()) {
            val line = Persona.pickAck(Random.Default, lastAck)
            acks[line]?.let {
                play(shell, it)
                ack = line
                lastAck = line
                timing.put("ack", true).put("ackMs", now() - start)
            }
        }
        replyTo(speech, timing, start, ready, ack) { phrase -> speakTo(shell, phrase, timing, start) }
        Probe.log(timing.put("rssMb", residentMb()).toString())
    }

    fun transcribe(speech: FloatArray): String? {
        val stream = recognizer.createStream()
        try {
            stream.acceptWaveform(Audio.cleanForAsr(speech), SAMPLE_RATE)
            recognizer.decode(stream)
            return Transcript.clean(recognizer.getResult(stream).text)
        } finally {
            stream.release()
        }
    }

    /**
     * The transcript the AI acts on. Google's recognizer (Indian English, biased toward expected
     * names) first; Parakeet if it's unavailable or fails, so a sentence is never lost.
     */
    fun transcribeFinal(speech: FloatArray, timing: JSONObject? = null): String? {
        val cloud = groq?.takeIf { online }
        if (cloud != null) {
            try {
                val text = cloud.transcribe(Audio.cleanForAsr(speech), bias)
                if (text != null && Transcript.suspectPhantom(text, speech.size.toDouble() / SAMPLE_RATE)) {
                    // Whisper says "Thank you." for line noise. Ask the on-device recognizer; if it hears nothing, there were no words.
                    val asr = google?.takeIf { it.available }
                    val local = if (asr != null) asr.transcribe(Audio.cleanForAsr(speech), bias)?.let(Transcript::clean) else transcribe(speech)
                    // The logged text is from a fixed list of phantom phrases, never real caller speech.
                    Probe.log(JSONObject().put("phantom", text.trim()).put("onDevice", if (local != null) "used" else "empty").toString())
                    timing?.put("asr", if (asr != null) "google" else "parakeet")
                    return local
                }
                if (text != null) {
                    timing?.put("asr", "groq")
                    return Transcript.clean(text)
                }
            } catch (e: Exception) {
                Probe.log("groq transcription failed, using on-device: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        val asr = google?.takeIf { it.available }
        if (asr != null) {
            val text = asr.transcribe(Audio.cleanForAsr(speech), bias)
            if (text != null) {
                timing?.put("asr", "google")
                return Transcript.clean(text)
            }
        }
        timing?.put("asr", "parakeet")
        return transcribe(speech)
    }

    /** Splits a long stretch of audio into sentences, as the live call does. Not for use during a call. */
    fun speechSegments(samples: FloatArray): List<FloatArray> {
        check(!active) { "the VAD is in use by a call" }
        vad.reset()
        val out = mutableListOf<FloatArray>()
        var i = 0
        while (i + VAD_WINDOW <= samples.size) {
            vad.acceptWaveform(samples.copyOfRange(i, i + VAD_WINDOW))
            while (!vad.empty()) { out += vad.front().samples; vad.pop() }
            i += VAD_WINDOW
        }
        vad.flush()
        while (!vad.empty()) { out += vad.front().samples; vad.pop() }
        vad.reset()
        return out
    }

    /** Transcribes one sentence, then streams Gemma's reply out phrase by phrase, timing each stage. */
    private fun replyTo(speech: FloatArray, timing: JSONObject, start: Long, ready: Early? = null, ack: String? = null, speak: (String) -> Unit) {
        val speculative = ready?.let { runCatching { it.result.get() }.getOrNull() }
        if (ready != null) timing.put("asrEarly", speculative != null)
        val said = if (speculative != null) {
            timing.put("asr", speculative.second)
            speculative.first
        } else {
            transcribeFinal(speech, timing)
        }
        timing.put("asrMs", now() - start)
        hearing = ""
        said?.let { record?.add("Caller", it) }
        if (cut()) {
            // The caller kept talking before we answered: don't guess at half a sentence. Their words lead the next message.
            pendingWords = Transcripts.merge(pendingWords, said)
            ack?.let { record?.add("AI", it) }
            timing.put("bargeIn", true).put("answered", false)
            return
        }
        val heard = Transcripts.merge(pendingWords, said)
        if (heard == null) {
            timing.put("skipped", "no words")
            return
        }
        pendingWords = null
        val firstTurn = callerTurns++ == 0
        var turn = chat ?: error("conversation not ready yet")

        var splitter = PhraseSplitter()
        val spoken = StringBuilder()
        val queued = mutableListOf<Pair<String, Long>>() // Each phrase and when it started playing.
        var phrases = 0
        fun say(phrase: String) {
            if (cut()) throw Interrupted()
            if (phrases == 0) timing.put("firstPhraseMs", now() - start)
            phraseStart = -1
            try {
                speak(phrase)
            } finally {
                if (phraseStart >= 0) queued += phrase to phraseStart
            }
            if (!timing.has("firstAudioMs")) timing.put("firstAudioMs", now() - start) // Streaming voice sets it sooner.
            phrases++
            spoken.append(phrase).append(' ')
        }

        fun stream() {
            turn.send(heard) { piece ->
                if (!timing.has("firstTokenMs")) timing.put("firstTokenMs", now() - start)
                splitter.add(piece).forEach(::say)
            }
        }
        try {
            stream()
        } catch (e: Exception) {
            when {
                cut() -> {} // Interrupted; handled below.
                e is IOException -> {
                    val groqChat = turn as? GroqChat ?: throw e
                    Probe.log("groq reply failed: ${e.javaClass.simpleName}: ${e.message}")
                    if (phrases == 0) {
                        // Nothing was said yet, so carry on with the same turn on the phone for the rest of the call.
                        turn = gemmaChat(groqChat.transcript())
                        chat = turn
                        online = false
                        groqChat.close()
                        splitter = PhraseSplitter()
                        timing.remove("firstTokenMs")
                        Probe.log("network lost mid-call: switched to on-device models")
                        try {
                            stream()
                        } catch (retry: Exception) {
                            if (!cut()) throw retry
                        }
                    }
                    // Otherwise part of the reply was already spoken: end it there and try Groq again next turn.
                }
                else -> throw e
            }
        }
        timing.put("llm", if (turn is GroqChat) "groq" else "gemma")
        if (cut()) {
            // Interrupted mid-reply. Keep (in the record and the chat's memory) only what had started playing.
            val heardOut = queued.filter { it.second <= cutAt }.joinToString(" ") { it.first }
            turn.amendLast(heard, heardOut.takeIf(String::isNotEmpty)?.let { "$it…" })
            if (heardOut.isEmpty()) pendingWords = heard // Nothing of the reply was heard: the next turn answers these words too.
            val line = listOfNotNull(ack, heardOut.takeIf(String::isNotEmpty)?.let { "$it…" }).joinToString(" ")
            if (line.isNotEmpty()) record?.add("AI", line)
            timing.put("bargeIn", true).put("phrases", phrases)
            return
        }
        splitter.finish()?.let(::say)
        if (phrases == 0) {
            // Never leave the caller in silence: the model can finish without producing any words.
            timing.put("emptyReply", true)
            say(EMPTY_REPLY)
        }
        timing.put("replyMs", now() - start).put("phrases", phrases)
        val reply = spoken.toString().trim()
        record?.add("AI", listOfNotNull(ack, reply).joinToString(" "))

        // If the caller is wrapping up, end the call after the AI's goodbye has finished playing,
        // so the caller doesn't have to hang up themselves.
        // A first "hi" must never end the call on its own: on turn one the AI has to say goodbye too.
        if ((Goodbye.callerIsLeaving(heard) && !firstTurn) || Goodbye.aiSaidGoodbye(reply)) {
            closing = true // No more interruptions: this is the final goodbye.
            Probe.log("caller said goodbye; hanging up after the AI finishes")
            awaitSpeechDone()
            Probe.hangUp()
        }
    }

    /** Blocks until the shell has finished speaking the queued audio. Used before hanging up. */
    private var speakingProbe: (() -> Boolean)? = null
    private fun awaitSpeechDone() {
        val isSpeaking = speakingProbe ?: return
        val deadline = now() + 8000 // Safety cap so a stuck queue can't hold the line open.
        while (active && isSpeaking() && now() < deadline) Thread.sleep(50)
        Thread.sleep(400) // Let the last words clear the line before disconnecting.
    }

    /** Speaks a line that isn't an answer (a nudge or sign-off) and records it as the AI's. */
    private fun speakAside(shell: IShellProbe, line: String) {
        speakTo(shell, line)
        record?.add("AI", line)
    }

    /**
     * Speaks one phrase, each chunk queued as it arrives so the caller hears it after the first
     * fraction of a second. Phrases are spoken one after another, each fully queued before the next.
     */
    private fun speakTo(shell: IShellProbe, phrase: String, timing: JSONObject? = null, start: Long = 0) {
        var first = true
        val voice = voiceStream(phrase, online) { chunk ->
            if (cut()) throw Interrupted() // The caller talked over this; stop feeding audio.
            val at = play(shell, Audio.floatsToPcm(chunk))
            if (first) {
                first = false
                phraseStart = at
            }
            if (timing != null && !timing.has("firstAudioMs")) timing.put("firstAudioMs", now() - start)
        }
        timing?.put("tts", voice)
    }

    /**
     * Voice chain: Groq's Orpheus if [cloud], then Piper. Hands 16 kHz chunks to
     * [onAudio] and returns which voice spoke ("orpheus" or "piper"). A voice that fails
     * before any audio went out is skipped; one that fails after audio started ends the phrase
     * there, so nothing is spoken twice. A failure inside [onAudio] (the call audio itself) is rethrown.
     */
    private fun voiceStream(phrase: String, cloud: Boolean, onAudio: (FloatArray) -> Unit): String {
        var delivered = false
        var sinkError: Exception? = null
        val emit = { chunk: FloatArray ->
            try {
                onAudio(chunk)
            } catch (e: Exception) {
                sinkError = e
                throw e
            }
            delivered = true
        }
        fun finished(tag: String, run: () -> Unit): Boolean = try {
            run()
            true
        } catch (e: Exception) {
            sinkError?.let { throw it }
            if (delivered) {
                Probe.log("$tag voice cut off mid-phrase: ${e.javaClass.simpleName}: ${e.message}")
                true
            } else {
                if (voiceWarned.add(tag)) Probe.log("$tag voice failed, trying the next: ${e.javaClass.simpleName}: ${e.message}")
                false
            }
        }
        val remote = groq?.takeIf { cloud }
        if (remote != null && finished("orpheus") { remote.speakStream(phrase) { emit(it) } }) return "orpheus"
        // The call runs at 16 kHz; the voice may be 22.05 kHz, so resample before injecting.
        val samples = synchronized(ttsLock) { tts.generate(phrase, 0, 1.0f).samples }
        emit(Audio.resample(samples, ttsRate, SAMPLE_RATE))
        return "piper"
    }

    /** Queues audio to the caller and returns when it will start playing (on our own clock). */
    private fun play(shell: IShellProbe, pcm: ByteArray): Long {
        val startsAt = playback.queue(now(), pcm.size / BYTES_PER_MS)
        var offset = 0
        while (offset < pcm.size) {
            val end = minOf(offset + MAX_BINDER_BYTES, pcm.size)
            shell.playSpeech(pcm.copyOfRange(offset, end))
            offset = end
        }
        return startsAt
    }

    private fun awaitSilence(shell: IShellProbe) {
        while (active && shell.isSpeaking) Thread.sleep(50)
        Thread.sleep(250) // Lets the last audio clear the call before listening again.
    }

    /** Runs a whole conversation with synthetic speech and no call, ending with a summary. */
    fun selfTest(questions: List<String>, call: CallRecord) {
        val opening = Persona.opening(owner)
        call.add("AI", opening)
        val started = now()
        workGen = interruptGen
        online = groq != null && Probe.onlineBlocker() == null
        voiceWarned.clear()
        val turn = if (online) GroqChat(groq!!, Persona.systemPrompt(owner), opening)
            else gemmaChat(listOf(Message.model(opening)))
        chat = turn
        record = call
        Probe.log(JSONObject().put("conversationReadyMs", now() - started).put("speculative", speculativeDecoding).toString())
        try {
            for (question in questions) {
                val timing = JSONObject().put("selfTest", true)
                val speech = Audio.resample(tts.generate(question, 0, 1.0f).samples, ttsRate, SAMPLE_RATE)
                val start = now()
                replyTo(speech, timing, start) { phrase -> tts.generate(phrase, 0, 1.0f) }
                Probe.log(timing.put("rssMb", residentMb()).toString())
            }
            val summaryStart = now()
            call.summary = chat!!.send(Persona.summaryRequest(owner)).trim()
            Probe.log(JSONObject().put("summaryMs", now() - summaryStart).toString())
            Probe.notifySummary(call)
        } finally {
            record = null
            runCatching { chat?.close() }
            chat = null
        }
    }

    private fun path(name: String) = File(modelDir, name).path

    private fun now() = System.nanoTime() / 1_000_000

    private fun round(value: Double) = Math.round(value * 100) / 100.0

    private fun residentMb(): Long = runCatching {
        File("/proc/self/statm").readText().split(" ")[1].toLong() * 4096 / (1024 * 1024)
    }.getOrDefault(-1)

    companion object {
        const val SAMPLE_RATE = 16000
        const val VAD_WINDOW = 512
        // ponytail: calibration knob. Lower is faster; raise it if callers still get cut off mid-sentence, lower it if replies feel slow.
        // Early transcription (EARLY_ASR_MS) means most of the transcript is ready by the time this closes.
        const val END_OF_SPEECH_SECONDS = 0.6f
        const val WINDOW_MS = 32 // One VAD window: 512 samples at 16 kHz.
        const val BYTES_PER_MS = 32 // 16 kHz mono 16-bit.
        // Calibration knob: caller speech this long over the AI interrupts it. Short "mm"s stay under it.
        const val BARGE_IN_SECONDS = 0.35f
        const val MAX_SPEECH_SECONDS = 15f
        const val PARTIAL_EVERY_WINDOWS = 20 // About 0.6 seconds of speech.
        const val MAX_TOKENS = 4096 // The whole call has to fit, since nothing is forgotten mid-call.
        const val MAX_OUTPUT_TOKENS = 160
        const val SILENCE_NUDGE_SECONDS = 8 // Calibration knob: quiet this long, the AI asks if they're still there.
        const val SILENCE_HANGUP_SECONDS = 6 // Calibration knob: still quiet this long after the nudge, hang up.
        const val PREPARED_MAX_AGE_MS = 120_000L // A prepared opening older than this is rewritten.
        // Calibration knob: shorter caller segments ("hi", "yes", a cough) get the reply directly, with no "Okay.".
        const val MIN_ACK_SECONDS = 1.2f
        // Calibration knob: this much quiet after speech starts the transcript early. Lower is faster
        // but wastes more requests on mid-sentence pauses; the result is dropped if they keep talking.
        const val EARLY_ASR_MS = 150
        const val EARLY_ASR_WINDOWS = (EARLY_ASR_MS * SAMPLE_RATE / 1000 + VAD_WINDOW - 1) / VAD_WINDOW // 32 ms windows, rounded up
        const val QUIET_LEVEL_FLOOR = 0.008f // A window counts as quiet below this level, or a tenth of the sentence's peak.
        const val QUIET_LEVEL_RATIO = 0.1f
        const val NUDGE = "Are you still there?"
        const val MAX_BINDER_BYTES = 200_000
        const val MODEL_FILE = "gemma4.litertlm"
        const val EMPTY_REPLY = "Sorry, I didn't catch that. Could you say it again?"
        val NO_THINKING = mapOf<String, Any>("enable_thinking" to false)
        val REQUIRED_FILES = listOf(
            "silero_vad.onnx",
            "parakeet/encoder.int8.onnx",
            "parakeet/decoder.int8.onnx",
            "parakeet/joiner.int8.onnx",
            "parakeet/tokens.txt",
            "piper/en_US-hfc_female-medium.onnx",
            "piper/lexicon-en-us.txt",
            "piper/tokens.txt",
            MODEL_FILE,
        )
    }
}

/** The language model for one call: on-device Gemma or Groq. Phrase splitting, goodbye and summary sit above it. */
private interface Chat {
    /** Sends the caller's words (or a request), streams pieces of the reply to [onPiece], returns the whole reply. */
    fun send(text: String, onPiece: (String) -> Unit = {}): String
    fun cancel()
    fun close()

    /**
     * The last [send] was interrupted. Rewrite memory of that exchange as the caller [user] line plus
     * only what was [spoken] (null: none of it was heard, so forget the exchange entirely).
     */
    fun amendLast(user: String, spoken: String?)
}

private class GemmaChat(
    private var conversation: Conversation,
    initial: List<Message>,
    private val rebuild: (List<Message>) -> Conversation,
) : Chat {
    private val history = initial.toMutableList()
    private var turnStart = 0

    override fun send(text: String, onPiece: (String) -> Unit): String {
        turnStart = history.size
        history += Message.user(text)
        val out = StringBuilder()
        runBlocking {
            conversation.sendMessageAsync(text, AiAgent.NO_THINKING).collect {
                val piece = it.toString()
                out.append(piece)
                onPiece(piece)
            }
        }
        val reply = out.toString().replace(Regex("(?s)<think>.*?</think>"), "").trim()
        history += Message.model(reply)
        return reply
    }

    override fun cancel() {
        conversation.cancelProcess()
    }

    override fun close() {
        conversation.close()
    }

    // The model has already taken in its whole (or cut-off) reply, so the conversation is rebuilt from the corrected history.
    override fun amendLast(user: String, spoken: String?) {
        while (history.size > turnStart) history.removeAt(history.lastIndex)
        if (spoken != null) {
            history += Message.user(user)
            history += Message.model(spoken)
        }
        runCatching { conversation.close() }
        conversation = rebuild(history.toList())
    }
}

/** Keeps the whole call as OpenAI-style messages, since Groq remembers nothing between requests. */
private class GroqChat(private val groq: Groq, system: String, opening: String) : Chat {
    private val messages = mutableListOf(message("system", system), message("assistant", opening))
    @Volatile private var cancelled = false
    private var turnStart = 0

    override fun amendLast(user: String, spoken: String?) {
        while (messages.size > turnStart) messages.removeAt(messages.lastIndex)
        if (spoken != null) {
            messages += message("user", user)
            messages += message("assistant", spoken)
        }
    }

    override fun send(text: String, onPiece: (String) -> Unit): String {
        cancelled = false
        turnStart = messages.size
        messages += message("user", text)
        try {
            val reply = groq.chat(messages.toList()) { if (!cancelled) onPiece(it) }
            messages += message("assistant", reply)
            return reply
        } catch (t: Throwable) {
            messages.removeAt(messages.lastIndex) // Leave the history as it was, so the turn can be retried.
            throw t
        }
    }

    /** The conversation so far without the instructions, as Gemma messages, to carry on on-device. */
    fun transcript(): List<Message> = messages.drop(1).map {
        if (it.getString("role") == "user") Message.user(it.getString("content")) else Message.model(it.getString("content"))
    }

    // ponytail: an in-flight request can't be aborted; its pieces are dropped and it ends by itself.
    override fun cancel() {
        cancelled = true
    }

    override fun close() {}

    private companion object {
        fun message(role: String, content: String) = JSONObject().put("role", role).put("content", content)
    }
}

/** Thrown to unwind a reply when the caller interrupts it. */
private class Interrupted : RuntimeException()

/** Whether the caller's speech over the AI is long enough, and the moment right, to interrupt it. Pure. */
object BargeIn {
    /** [loudMs] is how long the caller has been speaking; [lastWords] is true during the final goodbye or a hang-up. */
    fun shouldInterrupt(loudMs: Long, lastWords: Boolean): Boolean =
        !lastWords && loudMs >= (AiAgent.BARGE_IN_SECONDS * 1000).toLong()
}

/** Joins words that were cut off with the words that followed, so the model sees the whole sentence. */
object Transcripts {
    fun merge(earlier: String?, later: String?): String? = when {
        earlier.isNullOrBlank() -> later
        later.isNullOrBlank() -> earlier
        else -> "${earlier.trim()} ${later.trim()}"
    }
}

/** Our own account of the audio queued to the caller, to tell which phrases had started playing when they interrupted. */
class PlaybackClock {
    private var endsAt = 0L

    /** Queues [ms] of audio at time [now] and returns when it starts playing. */
    @Synchronized
    fun queue(now: Long, ms: Int): Long {
        val start = maxOf(endsAt, now)
        endsAt = start + ms
        return start
    }

    @Synchronized
    fun clear() {
        endsAt = 0
    }
}

/** Whether a transcript started during a pause can be used for the sentence that then ended. Pure, so it's testable. */
object EarlyAsr {
    /** [startSeq] and [nowSeq] are the loud-window counter when it started and when the sentence closed. */
    fun usable(startSeq: Long, nowSeq: Long): Boolean = startSeq == nowSeq
}

/** Decides what to do about a quiet caller. Pure, so it can be tested without a call. */
object Silence {
    enum class Action { NONE, NUDGE, HANG_UP }

    /** [silentMs] is time since the last activity; [nudged] is whether "still there?" was already asked. */
    fun action(silentMs: Long, nudged: Boolean): Action = when {
        nudged && silentMs >= AiAgent.SILENCE_HANGUP_SECONDS * 1000L -> Action.HANG_UP
        !nudged && silentMs >= AiAgent.SILENCE_NUDGE_SECONDS * 1000L -> Action.NUDGE
        else -> Action.NONE
    }
}

/** A growable float buffer, so each window doesn't allocate a new list. */
private class FloatBuffer {
    private var data = FloatArray(16000)
    private var size = 0
    fun add(values: FloatArray) {
        if (size + values.size > data.size) data = data.copyOf(maxOf(data.size * 2, size + values.size))
        System.arraycopy(values, 0, data, size, values.size)
        size += values.size
    }
    fun copy(): FloatArray = data.copyOf(size)
    fun clear() {
        size = 0
    }
}

/** How the assistant talks. Kept apart from the plumbing so it's easy to tune. */
object Persona {
    private class Opening(val greeting: String, val body: String, val ask: String)

    // Casual and short, but each one still says it's an AI and that the call is recorded. No pronouns for the owner.
    private fun templates(n: String) = listOf(
        Opening("Hey!", "This is $ASSISTANT_NAME, $n's AI. $n's tied up and can't get to the phone, and this call's recorded.", "Who's this, and what's it about?"),
        Opening("Hi there!", "$ASSISTANT_NAME here, $n's AI assistant. $n can't pick up right now, and this call's recorded.", "Who's calling, and what's it regarding?"),
        Opening("Hello!", "You've got $ASSISTANT_NAME, $n's AI. $n's busy at the moment, and just so you know, this call is recorded.", "May I ask who's calling?"),
        Opening("Hey there.", "I'm $ASSISTANT_NAME, $n's AI. $n can't get to the phone, and this call's recorded.", "Who's this?"),
        Opening("Hi!", "$ASSISTANT_NAME here, an AI picking up for $n, who isn't free right now. This call's being recorded.", "Who's this, and what's the call about?"),
        Opening("Hey!", "This is $ASSISTANT_NAME, $n's AI. $n can't come to the phone, so I'm answering, and this call's recorded.", "Who's this, and what's this about?"),
    )

    /** Quick acknowledgements spoken the instant the caller stops, before the real reply is ready. */
    val ACKS = listOf("Okay.", "Got it.", "Mm-hm.", "Sure.", "Oh, okay.", "Right.", "Alright.", "I see.")

    /** A random acknowledgement that isn't the one just used. */
    fun pickAck(random: Random, last: String?): String = ACKS.filter { it != last }.let { it[random.nextInt(it.size)] }

    /** What the assistant is called. Callers may address it by this name. */
    const val ASSISTANT_NAME = "Maya"

    /** Every opening for this owner and caller, so tests can check them all. */
    fun openings(owner: String, contact: String? = null): List<String> {
        val name = owner.ifBlank { "the owner" }
        return templates(name).map {
            // A saved contact is probably who's calling, but someone else may have their phone: confirm.
            if (contact != null) "${it.greeting} ${it.body} Is this ${firstName(contact)}?" else "${it.greeting} ${it.body} ${it.ask}"
        }
    }

    /** The first thing said on every call: a different casual line each time, with a light AI and recording disclosure. */
    fun opening(owner: String, contact: String? = null, random: Random = Random.Default): String =
        openings(owner, contact).let { it[random.nextInt(it.size)] }

    private fun firstName(contact: String) = contact.trim().split(" ").first()

    fun systemPrompt(owner: String, contact: String? = null): String {
        val name = owner.ifBlank { "the owner" }
        val callerId = if (contact != null) {
            "\n\nCaller ID: this number is saved in $name's contacts as \"$contact\". You opened by asking if it's ${firstName(contact)}. " +
                "If they say yes, use that name and spell it exactly like that; don't ask for their name again. " +
                "If they say no, ask who's calling."
        } else {
            ""
        }
        return """
            You are ${Persona.ASSISTANT_NAME}, $name's AI assistant, picking up $name's phone because $name can't get to it. Callers may call you ${Persona.ASSISTANT_NAME}. If asked who you are, say "I'm ${Persona.ASSISTANT_NAME}, $name's AI assistant". This is a live phone call; the caller hears everything you say, spoken aloud by a text-to-speech voice. You've already introduced yourself and said the call is recorded, so never introduce yourself again.

            How you speak:
            - Like a real, easygoing person on the phone, not a receptionist or a script. Casual, warm, natural.
            - One short sentence per reply, two at most. Around twelve words.
            - Use contractions (I'm, they're, don't) and little natural reactions: "Oh okay", "Got it", "Sure, sure", "Right", "Ah, okay". Vary them; don't open every reply the same way.
            - Plain spoken English. No lists, symbols or formatting.
            - Ask what the call is about early and simply: "What's it about?".
            - Say the caller's name once you know it, and refer to the owner as "$name", never "he" or "she".
            - Never use stiff words like assist, provide, kindly, regarding or "how may I help".

            Speech recognition sometimes cuts the caller off mid-sentence. If what they said seems unfinished, just say a short "Mm-hm, go on?" instead of guessing.

            Every reply of yours is spoken right after a quick acknowledgement like "Okay" or "Got it", so never begin with one yourself.

            Your goal, in order:
            1. Get the caller's name. If you don't have it yet, politely ask ("May I ask who's calling?").
            2. Once you know their name, use it and ask what the call is about ("Oh hey [name]. What's this about?").
            3. Take their message. Repeat the key point back in your own words to confirm, and say you'll let $name know.
            4. If they give a phone number, read it back digit by digit to check it.
            5. If asked something about $name's plans, schedule or whereabouts: you genuinely don't know and can't check or promise anything, so say so and offer to pass on a message.
            6. When they're done or say goodbye, give a short friendly goodbye — the call ends automatically after that, so don't keep talking. If they've already told you why they called and then only acknowledge ("okay", "fine", "thanks", "that's it", "nothing else", "hmm"), wrap up right away with one short goodbye sentence (for example "Thanks, I'll let $name know. Goodbye!") instead of asking more questions.

            Important:
            - You are talking TO the caller. Messages are for $name, never for the caller.
            - Only ask one thing at a time. Don't repeat a question they've already answered.
            - If you didn't catch a name or number, ask them to say it again.

            - A greeting like "hi", "hello" or "yes?" just means they're on the line: greet them back and ask what the call is about. Never treat it as a goodbye.

            Understanding the caller:
            - Most callers are in India. They speak Indian English and often mix in Hindi or Telugu words (for example "haan", "nahi", "acha", "bhai", "anna", "akka", "ledu", "cheppu", "jaldi", "paisa"). Understand those words, but always reply in simple English.
            - What the caller says reaches you through speech recognition on a phone line, so words can be misheard, especially names, numbers and Indian words. Read past obvious mistakes using the context of the whole call.
            - Any word that sounds like "$name" (for example with a different first letter or vowel) means $name.
            - The caller may be $name's family or friend. If they say "my brother", "my son", "my friend" and then name $name, they mean $name, not someone else. Keep track of who is who.
            - If the caller's name sounds unusual or unclear, check it once: "Sorry, was that [name]?" Once confirmed, keep using exactly that spelling.
            - Numbers may come as words ("nine eight four") or digits; keep them as digits.$callerId
        """.trimIndent()
    }

    fun summaryRequest(owner: String, contact: String? = null): String {
        val name = owner.ifBlank { "the owner" }
        val saved = contact?.let { "The caller's number is saved in $name's contacts as \"$it\"; if they confirmed that's them, use that exact name. " }.orEmpty()
        return "The call has ended. Write a summary for $name using only what the caller actually said. $saved" +
            "Hindi or Telugu words the caller used should be translated into English. Speech " +
            "recognition may have misheard words; use the whole conversation to work out what they meant. Anyone the " +
            "caller describes who is really $name (for example \"my brother $name\") is $name; say so, e.g. " +
            "\"Your brother\". Write to $name as \"you\".\n" +
            "Reply with exactly these five lines and nothing else, each starting with the label shown:\n" +
            "Caller: their name, plus how they know $name if they said (e.g. \"Ravi, your brother\"). Write unknown if not given.\n" +
            "Reason: why they called, in under ten words.\n" +
            "Message: one or two sentences: what they want you to know or do.\n" +
            "Callback: any phone number as digits exactly as given, and any time. Write none if not given.\n" +
            "Urgency: exactly one word, HIGH, MEDIUM or LOW, based on how urgent the caller made it sound."
    }
}

/** Decides when the caller is ending the call, so the AI can hang up for them. */
object Goodbye {
    // Clear "I'm done / end the call" cues, and plain farewells.
    private val phrases = listOf(
        "bye", "goodbye", "good bye", "see you", "talk later", "talk to you later", "take care",
        "that's all", "that's it", "that is all", "nothing else", "i'm done", "im done", "we're done",
        "cut the call", "end the call", "hang up", "disconnect", "gotta go", "have to go", "i'll go",
        "thanks bye", "ok bye", "okay bye", "thank you bye", "ok thank you", "okay thank you", "ok thanks",
        "okay thanks", "thank you so much", "nothing more",
    )

    // Explicit "end it now" requests, matched anywhere in the sentence.
    private val requests = listOf("hang up", "hangup", "disconnect", "that's all", "nothing else")

    // "Cut the call" as speech recognition actually hears it on a phone line: "cut the corn",
    // "cut the kal", "end the col", "cut this line"...
    private val endRequest = Regex("\\b(cut|end|close|drop|stop)\\s+(the|this|my)\\s+(c|k)\\w*|\\b(cut|end)\\s+(the|this)\\s+(line|phone|conversation)")

    // How the AI's own reply ends when it is saying goodbye. It's told the call ends after that.
    private val farewell = Regex(
        "\\b(good ?bye|bye|take care|talk soon|thanks for calling|thank you for calling|" +
            "have a (good|great|nice|lovely|wonderful) (day|evening|night|one|weekend|afternoon))\\b",
    )

    fun callerIsLeaving(said: String): Boolean {
        val text = said.lowercase().replace(",", "").trim().trimEnd('.', '!', '?', ' ')
        if (text.isEmpty()) return false
        if (requests.any { text.contains(it) } || endRequest.containsMatchIn(text)) return true
        // A farewell at the END of the message ("ok thanks bye"), or the whole message being one.
        // Not a prefix, so "goodbye party tomorrow" doesn't count.
        return phrases.any { text == it || text.endsWith(" $it") }
    }

    /** True when the AI's reply finishes with a farewell, so the conversation is over. */
    fun aiSaidGoodbye(reply: String): Boolean {
        val last = reply.lowercase().split('.', '!', '?').lastOrNull { it.isNotBlank() } ?: return false
        return farewell.containsMatchIn(last)
    }
}

object Transcript {
    private val phantoms = setOf(
        "", "thank you", "thank you very much", "thanks for watching", "thank you for watching",
        "thanks", "bye", "bye bye", "you", "okay",
    )

    /**
     * Whisper invents short stock phrases ("Thank you.") for noise. True for a segment under 1.5 s whose
     * whole text is one of them, so it can be double-checked on the phone. Real speech that merely starts with one isn't.
     */
    fun suspectPhantom(text: String, seconds: Double): Boolean {
        val plain = text.lowercase().map { if (it.isLetterOrDigit()) it else ' ' }.joinToString("").replace(Regex("\\s+"), " ").trim()
        return seconds < 1.5 && plain in phantoms
    }

    /** Removes the recogniser's non-speech markers such as [BLANK_AUDIO]. Returns null if no words remain. */
    fun clean(raw: String): String? {
        val text = raw.replace(Regex("\\[[^]]*]|\\([^)]*\\)"), " ").replace(Regex("\\s+"), " ").trim()
        return text.takeIf { value -> value.count(Char::isLetter) >= 2 }
    }
}
