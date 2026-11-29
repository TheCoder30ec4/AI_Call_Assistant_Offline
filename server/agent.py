# agent.py — local STT (Cactus Whistle) + Groq LLM + local TTS (Supertonic 3). Behaviour: CONTRACT §3-§5.
import asyncio
import json
import os
import re
from pathlib import Path

import numpy as np

os.environ.setdefault("CACTUS_TELEMETRY", "0")  # must be set before cactus is imported

from cactus import Whistle  # noqa: E402
from supertonic import TTS as Supertonic  # noqa: E402

from livekit import agents, rtc  # noqa: E402
from livekit.agents import Agent, AgentServer, AgentSession, JobProcess, llm, stt, tts, utils  # noqa: E402
from livekit.agents.types import DEFAULT_API_CONNECT_OPTIONS, NOT_GIVEN  # noqa: E402
from livekit.plugins import openai, silero  # noqa: E402

MODEL_DIR = Path(os.getenv("SUPERTONIC_MODEL_DIR") or Path(__file__).parent / "models" / "supertonic-3")
LANG = os.getenv("STT_LANG", "en")  # Whistle: en/de/fr/es/it/nl/pl. Supertonic speaks it too.
TOPIC = "call"
FAREWELL = re.compile(r"\b(good\s?bye|bye|take care|have a (great|good|nice|wonderful|lovely) (day|evening|night))\W*$", re.I)


class CactusSTT(stt.STT):
    """Non-streaming; AgentSession wraps it with VAD so each utterance is transcribed once."""

    def __init__(self):
        super().__init__(capabilities=stt.STTCapabilities(streaming=False, interim_results=False))
        self._model = Whistle()

    async def _recognize_impl(self, buffer, *, language=NOT_GIVEN, conn_options):
        frame = rtc.combine_audio_frames(buffer)
        if frame.sample_rate != 16000:  # Whistle wants 16 kHz mono float32
            rs = rtc.AudioResampler(frame.sample_rate, 16000, num_channels=frame.num_channels)
            frame = rtc.combine_audio_frames(rs.push(frame) + rs.flush())
        pcm = np.frombuffer(frame.data, np.int16).reshape(-1, frame.num_channels).mean(axis=1)
        result = await asyncio.to_thread(self._model.transcribe, (pcm / 32768).astype(np.float32), language=LANG)
        return stt.SpeechEvent(
            type=stt.SpeechEventType.FINAL_TRANSCRIPT,
            alternatives=[stt.SpeechData(language=result.get("language") or LANG, text=result["text"].strip())],
        )


class SupertonicTTS(tts.TTS):
    """Non-streaming; AgentSession wraps it to synthesize sentence by sentence."""

    def __init__(self, voice=None):
        """voice: preset name (F1-F5, M1-M5) or path to a cloned voice-style .json."""
        voice = voice or os.getenv("SUPERTONIC_VOICE", "F1")
        self.engine = Supertonic(model="supertonic-3", model_dir=MODEL_DIR, auto_download=False)
        if voice.endswith(".json"):
            self.style = self.engine.get_voice_style_from_path(voice)
        else:
            self.style = self.engine.get_voice_style(voice)
        super().__init__(capabilities=tts.TTSCapabilities(streaming=False), sample_rate=self.engine.sample_rate, num_channels=1)

    def synthesize(self, text, *, conn_options=DEFAULT_API_CONNECT_OPTIONS):
        return _SupertonicStream(tts=self, input_text=text, conn_options=conn_options)


class _SupertonicStream(tts.ChunkedStream):
    async def _run(self, output_emitter):
        output_emitter.initialize(
            request_id=utils.shortuuid(), sample_rate=self._tts.sample_rate, num_channels=1, mime_type="audio/pcm"
        )
        # Supertonic raises on any char it can't speak (e.g. Telugu script, emoji); drop them instead of losing the reply
        _, bad = self._tts.engine.model.text_processor.validate_text(self.input_text)
        # also drop non-Latin letters: Supertonic accepts some Telugu glyphs and would mumble the remainder
        text = "".join(c for c in self.input_text if c not in bad and not (c.isalpha() and ord(c) > 0x24F))
        if any(c.isalnum() for c in text):
            wav, _ = await asyncio.to_thread(self._tts.engine.synthesize, text, voice_style=self._tts.style, lang=LANG)
            output_emitter.push((np.clip(wav.squeeze(), -1, 1) * 32767).astype(np.int16).tobytes())
        else:  # nothing speakable: LiveKit errors on zero frames, so push 10ms of silence
            output_emitter.push(bytes(2 * self._tts.sample_rate // 100))
        output_emitter.flush()


def prewarm(proc: JobProcess):
    # load models once per worker process, not per call
    proc.userdata["vad"] = silero.VAD.load()
    proc.userdata["stt"] = CactusSTT()
    proc.userdata["tts"] = SupertonicTTS()


# Each warm process holds its own Silero, Whistle and Supertonic (~680 MB). The SDK default is one per
# CPU core; one is enough for a single phone. Raise NUM_IDLE_PROCESSES for concurrent calls.
server = AgentServer(setup_fnc=prewarm, num_idle_processes=int(os.getenv("NUM_IDLE_PROCESSES", "1")))


def opening(owner: str, contact: str | None) -> str:
    who = f"Is this {contact.split()[0]}?" if contact and contact.strip() else "May I ask who is calling?"
    return f"Hello, this is Maya, {owner}'s AI assistant. {owner} can't pick up right now, and this call is being recorded. {who}"


def instructions(owner: str, contact: str | None) -> str:
    return (
        f"You are Maya, an AI voice assistant answering a phone call on behalf of {owner}, who cannot pick up. "
        "You have already said you are an AI and that the call is recorded. Find out who is calling and why, "
        f"and say you will pass the message to {owner}. Keep replies to one or two short sentences, conversational, "
        "no markdown or emojis. Never invent facts about the owner or promise anything. When the conversation is "
        "finished, end with a short goodbye. Always reply in English using the Latin alphabet, even if asked to "
        "switch; your voice can't speak other languages, so say so politely if the caller asks."
        + (f" The caller may be {contact}." if contact else "")
    )


@server.rtc_session(agent_name="call-assistant")  # explicit dispatch: the token's room config requests this name
async def call_assistant(ctx: agents.JobContext):
    meta = json.loads(ctx.job.metadata or "{}")
    owner = (meta.get("owner") or "the owner of this phone").strip()
    contact = meta.get("contact")

    answered = asyncio.Event()
    closing = False
    tasks: set[asyncio.Task] = set()

    def spawn(coro):
        t = asyncio.ensure_future(coro)
        tasks.add(t)
        t.add_done_callback(tasks.discard)

    async def send(msg: dict):
        try:
            await ctx.room.local_participant.publish_data(json.dumps(msg), reliable=True, topic=TOPIC)
        except Exception as e:  # room may already be gone
            print(json.dumps({"event": "send_failed", "type": msg.get("type"), "err": str(e)}), flush=True)

    async def finish():
        nonlocal closing
        if closing:
            return
        closing = True
        await session.aclose()
        await ctx.delete_room()
        ctx.shutdown(reason="call ended")

    def on_data(pkt: rtc.DataPacket):
        if pkt.topic != TOPIC:
            return
        try:
            kind = json.loads(pkt.data).get("type")
        except (ValueError, AttributeError):
            return
        if kind == "answered":
            answered.set()
        elif kind == "ended":
            spawn(finish())

    ctx.room.on("data_received", on_data)
    ctx.room.on("participant_disconnected", lambda p: spawn(finish()) if p.identity == "phone" else None)

    session = AgentSession(
        vad=ctx.proc.userdata["vad"],
        stt=ctx.proc.userdata["stt"],
        llm=openai.LLM(  # Groq is OpenAI-compatible
            model=os.getenv("GROQ_MODEL", "openai/gpt-oss-20b"),
            # gpt-oss can't fully disable thinking; "low" is its minimum. qwen models accept "none".
            reasoning_effort=os.getenv("GROQ_REASONING", "low"),
            base_url="https://api.groq.com/openai/v1",
            api_key=os.environ["GROQ_API_KEY"],
        ),
        tts=ctx.proc.userdata["tts"],
        turn_detection="vad",
    )

    retrying = False  # §5: say sorry once, retry once, then keep listening

    @session.on("user_input_transcribed")
    def _(ev):
        nonlocal retrying
        if ev.is_final and ev.transcript.strip():
            retrying = False
            spawn(send({"type": "line", "role": "caller", "text": ev.transcript.strip()}))

    @session.on("error")
    def _(ev):
        nonlocal retrying
        if not isinstance(ev.error, llm.LLMError) or closing:
            return
        print(json.dumps({"event": "llm_error", "recoverable": ev.error.recoverable}), flush=True)
        if not retrying:
            retrying = True
            session.say("Sorry, give me a second.")
            session.generate_reply()

    @session.on("metrics_collected")
    def _(ev):
        if ev.metrics.type != "vad_metrics":  # vad fires every ~100 ms, pure noise
            print(json.dumps({"event": "metrics", **ev.metrics.model_dump(mode="json", exclude_none=True)}), flush=True)

    @session.on("speech_created")
    def _(ev):
        def done(h):
            text = " ".join(
                (m.text_content or "").strip() for m in h.chat_items if getattr(m, "role", None) == "assistant"
            ).strip()
            if h.interrupted:
                spawn(send({"type": "flush"}))
            if text:
                spawn(send({"type": "line", "role": "ai", "text": text}))
                if not h.interrupted and FAREWELL.search(text):
                    spawn(send({"type": "hangup", "reason": "goodbye"}))

        ev.speech_handle.add_done_callback(done)

    @session.on("close")
    def _(ev):
        spawn(finish())

    await ctx.connect()
    await session.start(room=ctx.room, agent=Agent(instructions=instructions(owner, contact)))
    await send({"type": "ready"})
    await answered.wait()
    session.say(opening(owner, contact))


if __name__ == "__main__":
    agents.cli.run_app(server)
