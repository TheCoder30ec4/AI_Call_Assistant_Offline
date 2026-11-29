package app.offlinevoice.callprobe

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Groq Cloud client. Blocking calls; run off the main thread. Throws IOException on HTTP/network errors. */
class Groq(private val apiKey: String) {

    /** Whisper. [speech] is 16 kHz mono floats; [names] biases spelling (sent as `prompt`, capped to ~600 chars). language="en". Returns raw text or null if empty. */
    fun transcribe(speech: FloatArray, names: List<String>): String? {
        val pcm = Audio.floatsToPcm(speech)
        val boundary = "----groq" + System.nanoTime()
        val body = ByteArrayOutputStream()
        fun field(name: String, value: String) = body.write(
            "--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray(),
        )
        field("model", STT); field("language", "en"); field("response_format", "json"); field("temperature", "0")
        if (names.isNotEmpty()) field("prompt", "Names: ${names.joinToString(", ")}.".take(600))
        body.write(
            ("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n" +
                "Content-Type: audio/wav\r\n\r\n").toByteArray(),
        )
        body.write(Audio.wavHeader(pcm.size, 16000)); body.write(pcm)
        body.write("\r\n--$boundary--\r\n".toByteArray())
        val text = call("/audio/transcriptions", "multipart/form-data; boundary=$boundary", body.toByteArray()) {
            JSONObject(String(it.readBytes(), Charsets.UTF_8)).optString("text")
        }
        return text.trim().ifEmpty { null }
    }

    /** Qwen streaming chat. [messages] are OpenAI-format {"role","content"} objects. Calls [onDelta] per content piece; returns the full text. */
    fun chat(messages: List<JSONObject>, onDelta: (String) -> Unit = {}): String {
        val req = JSONObject()
            .put("model", LLM).put("messages", JSONArray(messages)).put("stream", true)
            .put("reasoning_effort", "none")
            .put("max_completion_tokens", 256).put("temperature", 0.6)
        return call("/chat/completions", "application/json", req.toString().toByteArray()) { readSse(it, onDelta) }
    }

    /** Orpheus TTS. Returns 16 kHz mono floats, resampled from whatever rate the WAV reports. */
    fun speak(text: String): FloatArray {
        var all = FloatArray(0)
        speakStream(text) { all += it }
        return all
    }

    /** Orpheus TTS, streamed: calls [onAudio] with 16 kHz mono float chunks as soon as they arrive (each ≥ ~80 ms of audio except the last). Throws IOException if the request fails; if it fails after some audio was delivered, it still throws. */
    fun speakStream(text: String, onAudio: (FloatArray) -> Unit) {
        val req = JSONObject().put("model", TTS).put("voice", VOICE).put("input", clip(text))
            .put("response_format", "wav")
        call("/audio/speech", "application/json", req.toString().toByteArray()) { input ->
            var resampler: StreamResampler? = null
            var pending = FloatArray(0)
            try {
                Audio.streamWav(input) { samples, rate ->
                    val r = resampler ?: StreamResampler(rate, 16000).also { resampler = it }
                    pending += r.push(samples)
                    if (pending.size >= MIN_CHUNK) { onAudio(pending); pending = FloatArray(0) }
                }
            } catch (e: IllegalArgumentException) {
                throw IOException("Groq /audio/speech: bad WAV: ${e.message}")
            }
            pending += resampler?.flush() ?: FloatArray(0)
            if (pending.isNotEmpty()) onAudio(pending)
        }
    }

    /** Opens the TLS connection ahead of the first real request (GET /models). Swallows every error. */
    fun warmUp() {
        try {
            val conn = URL("$BASE/models").openConnection() as HttpURLConnection
            conn.connectTimeout = 3000
            conn.readTimeout = 5000
            conn.setRequestProperty("Authorization", "Bearer $apiKey")
            try { conn.inputStream.use { it.readBytes() } } catch (e: IOException) { conn.disconnect() }
        } catch (e: Exception) { /* ponytail: best-effort, the real call reports any real failure */ }
    }

    /** POSTs [body] to [path]; [read] parses the 2xx stream. Non-2xx throws without ever echoing the key. */
    // ponytail: disconnect only on failure. On success the stream is drained and closed so keep-alive
    // returns the socket to the pool; disconnecting every time cost a TCP+TLS handshake per request.
    private fun <T> call(path: String, contentType: String, body: ByteArray, read: (java.io.InputStream) -> T): T {
        val conn = URL(BASE + path).openConnection() as HttpURLConnection
        var ok = false
        try {
            conn.connectTimeout = 3000
            conn.readTimeout = 20000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Authorization", "Bearer $apiKey")
            conn.setRequestProperty("Content-Type", contentType)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.use { String(it.readBytes(), Charsets.UTF_8) }.orEmpty()
                throw IOException("Groq $path HTTP $code: ${err.take(200)}")
            }
            return conn.inputStream.use { val r = read(it); runCatching { it.readBytes() }; r }.also { ok = true }
        } finally {
            if (!ok) conn.disconnect()
        }
    }

    companion object {
        const val LLM = "qwen/qwen3.8-27b"; const val STT = "whisper-large-v3-turbo"
        const val TTS = "canopylabs/orpheus-v1-english"; const val VOICE = "hannah"
        private const val MIN_CHUNK = 1280 // 80 ms at 16 kHz
        private const val BASE = "https://api.groq.com/openai/v1"

        /** Reads an SSE chat stream to `[DONE]`/EOF, calling [onDelta] per piece; returns the full text. Does not close [input]. */
        // ponytail: manual readLine loop — forEachLine/use would close the stream, which call() still drains for keep-alive.
        internal fun readSse(input: java.io.InputStream, onDelta: (String) -> Unit): String {
            val reader = java.io.BufferedReader(java.io.InputStreamReader(input, Charsets.UTF_8))
            val out = StringBuilder()
            while (true) {
                val line = reader.readLine() ?: break
                deltaOf(line)?.let { out.append(it); onDelta(it) }
                if (line.trim() == "data: [DONE]") break
            }
            return out.toString()
        }

        /** TTS input limit: at most 200 chars, cut at the last space when there is one. */
        private fun clip(text: String): String {
            val t = text.trim()
            if (t.length <= 200) return t
            val cut = t.substring(0, 200)
            return cut.substring(0, cut.lastIndexOf(' ').takeIf { it > 0 } ?: 200)
        }

        /** Pure SSE parser: content delta of one `data: {...}` line, or null (incl. `[DONE]`, non-data lines). */
        // ponytail: hand-rolled string scan, not org.json — android.jar's org.json is a stub in JVM unit tests.
        // Assumes `content` is the first "content" key after "delta" (true for chat.completion.chunk).
        fun deltaOf(line: String): String? {
            if (!line.startsWith("data:")) return null
            val json = line.substring(5).trim()
            if (json == "[DONE]") return null
            val delta = json.indexOf("\"delta\"")
            if (delta < 0) return null
            return jsonStringAfter(json, "content", delta)?.ifEmpty { null }
        }

        /** The unescaped string value of the first `"key":"..."` at or after [from], or null if absent or not a string. */
        internal fun jsonStringAfter(json: String, key: String, from: Int = 0): String? {
            val k = json.indexOf("\"$key\"", from)
            if (k < 0) return null
            var i = k + key.length + 2
            while (i < json.length && (json[i] == ' ' || json[i] == ':')) i++
            if (i >= json.length || json[i] != '"') return null // null or non-string value
            val out = StringBuilder()
            i++
            while (i < json.length && json[i] != '"') {
                val c = json[i++]
                if (c != '\\' || i >= json.length) { out.append(c); continue }
                when (val e = json[i++]) {
                    'n' -> out.append('\n'); 't' -> out.append('\t'); 'r' -> out.append('\r')
                    'b' -> out.append('\b'); 'f' -> out.append('\u000c')
                    'u' -> if (i + 4 <= json.length) {
                        out.append(json.substring(i, i + 4).toIntOrNull(16)?.toChar() ?: '?'); i += 4
                    }
                    else -> out.append(e) // \" \\ \/
                }
            }
            return out.toString()
        }
    }
}
