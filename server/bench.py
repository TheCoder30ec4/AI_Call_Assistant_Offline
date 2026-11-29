# bench.py — fake phone (CONTRACT §4): token -> join -> publish `caller` -> wait ready -> answered -> play WAV turns.
# Prints per-turn latency (end of caller audio -> first non-silent agent audio frame) and the median as JSON.
#   local:  uv run bench.py --api-key devkey --api-secret secret a.wav b.wav
#   remote: uv run bench.py --token-url http://<ip>:7890/token --secret $APP_SECRET a.wav
import argparse
import asyncio
import json
import os
import statistics
import time
import urllib.request
import wave

import numpy as np

from livekit import rtc

RATE = 48000
FRAME_MS = 20
SILENCE_RMS = 150  # int16 RMS above this counts as agent speech


def get_token(a) -> dict:
    if a.token_url:
        req = urllib.request.Request(
            a.token_url,
            json.dumps({"owner": a.owner, "contact": a.contact}).encode(),
            {"Authorization": f"Bearer {a.secret}", "Content-Type": "application/json"},
        )
        return json.load(urllib.request.urlopen(req, timeout=5))
    os.environ.update(LIVEKIT_API_KEY=a.api_key, LIVEKIT_API_SECRET=a.api_secret, LIVEKIT_PUBLIC_URL=a.url)
    import token_server  # mint locally, same grants/dispatch as the real endpoint

    return token_server.make_token(a.owner, a.contact)


def load_wav(path: str) -> np.ndarray:
    """-> mono int16 at 48 kHz."""
    with wave.open(path) as w:
        raw, ch, sr = w.readframes(w.getnframes()), w.getnchannels(), w.getframerate()
        assert w.getsampwidth() == 2, "need 16-bit PCM WAV"
    pcm = np.frombuffer(raw, np.int16).reshape(-1, ch).mean(axis=1).astype(np.int16)
    if sr != RATE:
        rs = rtc.AudioResampler(sr, RATE, num_channels=1)
        f = rtc.AudioFrame(pcm.tobytes(), sr, 1, len(pcm))
        out = rs.push(f) + rs.flush()
        pcm = np.frombuffer(b"".join(bytes(x.data) for x in out), np.int16)
    return pcm


class Phone:
    def __init__(self):
        self.room = rtc.Room()
        self.source = rtc.AudioSource(RATE, 1)
        self.ready = asyncio.Event()
        self.agent_audio_at = asyncio.Event()  # set when the agent emits a non-silent frame
        self.first_audio_t = 0.0
        self.last_audio_t = 0.0
        self.t_next = 0.0

    def send(self, msg: dict):
        return self.room.local_participant.publish_data(json.dumps(msg), reliable=True, topic="call")

    async def connect(self, url, token):
        def on_data(p: rtc.DataPacket):
            if p.topic != "call":
                return
            m = json.loads(p.data)
            if m.get("type") == "ready":
                self.ready.set()
            elif m.get("type") in ("line", "hangup", "flush"):
                print(json.dumps({"agent_msg": m}), flush=True)

        async def pump(track):
            async for ev in rtc.AudioStream(track, sample_rate=16000, num_channels=1):
                x = np.frombuffer(ev.frame.data, np.int16).astype(np.float32)
                if x.size and np.sqrt((x * x).mean()) > SILENCE_RMS:
                    now = time.monotonic()
                    if not self.agent_audio_at.is_set():
                        self.first_audio_t = now
                        self.agent_audio_at.set()
                    self.last_audio_t = now

        self.room.on("data_received", on_data)
        self.room.on("track_subscribed", lambda t, pub, p: asyncio.ensure_future(pump(t)) if t.kind == rtc.TrackKind.KIND_AUDIO else None)
        await self.room.connect(url, token)
        track = rtc.LocalAudioTrack.create_audio_track("caller", self.source)
        await self.room.local_participant.publish_track(
            track, rtc.TrackPublishOptions(source=rtc.TrackSource.SOURCE_MICROPHONE)
        )
        self.t_next = time.monotonic()

    async def push(self, pcm: np.ndarray):
        """Real-time paced: one 20 ms frame per 20 ms of wall clock."""
        n = RATE * FRAME_MS // 1000
        for i in range(0, len(pcm), n):
            chunk = pcm[i : i + n]
            if len(chunk) < n:
                chunk = np.pad(chunk, (0, n - len(chunk)))
            await self.source.capture_frame(rtc.AudioFrame(chunk.tobytes(), RATE, 1, n))
            self.t_next += FRAME_MS / 1000
            await asyncio.sleep(max(0, self.t_next - time.monotonic()))

    async def silence_until(self, cond, timeout):
        z = np.zeros(RATE * FRAME_MS // 1000, np.int16)
        end = time.monotonic() + timeout
        while not cond() and time.monotonic() < end:
            await self.push(z)
        return cond()

    async def drain_agent(self, quiet_s=3.0, timeout=30):
        """Feed silence until the agent has been quiet for quiet_s (opening or reply finished)."""
        await self.silence_until(lambda: self.agent_audio_at.is_set(), timeout)
        await self.silence_until(lambda: time.monotonic() - self.last_audio_t > quiet_s, timeout)


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("wavs", nargs="+")
    ap.add_argument("--token-url")
    ap.add_argument("--secret", default=os.getenv("APP_SECRET"))
    ap.add_argument("--url", default="ws://localhost:7880", help="LiveKit URL (local minting only)")
    ap.add_argument("--api-key", default=os.getenv("LIVEKIT_API_KEY"))
    ap.add_argument("--api-secret", default=os.getenv("LIVEKIT_API_SECRET"))
    ap.add_argument("--owner", default="Alex")
    ap.add_argument("--contact", default=None)
    ap.add_argument("--timeout", type=float, default=20)
    a = ap.parse_args()

    tok = get_token(a)
    p = Phone()
    await p.connect(tok["url"], tok["token"])
    await asyncio.wait_for(p.ready.wait(), 60)
    await p.send({"type": "answered"})
    t0 = time.monotonic()
    p.agent_audio_at.clear()
    await p.drain_agent()
    print(json.dumps({"opening_first_audio_ms": round((p.first_audio_t - t0) * 1000)}), flush=True)

    results = []
    for path in a.wavs:
        pcm = load_wav(path)
        p.agent_audio_at.clear()
        await p.push(pcm)
        t_end = time.monotonic()  # end of caller audio
        p.agent_audio_at.clear()  # only agent audio after the caller stopped counts
        if await p.silence_until(lambda: p.agent_audio_at.is_set(), a.timeout):
            ms = round((p.first_audio_t - t_end) * 1000)
        else:
            ms = None
        results.append(ms)
        print(json.dumps({"turn": path, "latency_ms": ms}), flush=True)
        await p.drain_agent(timeout=a.timeout + 20)
    good = [m for m in results if m is not None]
    print(json.dumps({"turns": results, "median_ms": statistics.median(good) if good else None}))
    await p.send({"type": "ended"})
    await asyncio.sleep(0.3)
    await p.room.disconnect()


if __name__ == "__main__":
    asyncio.run(main())
