import asyncio
import os

import numpy as np
import pytest

from livekit import rtc

pytestmark = pytest.mark.skipif(not os.getenv("SUPERTONIC_MODEL_DIR"), reason="SUPERTONIC_MODEL_DIR not set")


@pytest.fixture(scope="module")
def models():
    import agent

    return agent.SupertonicTTS(), agent.CactusSTT()


async def synth(tts, text) -> rtc.AudioFrame:
    frames = [ev.frame async for ev in tts.synthesize(text)]
    return rtc.combine_audio_frames(frames)


def test_tts_to_stt(models):
    tts, stt = models

    async def run():
        frame = await synth(tts, "Hello there, how can I help you with your order today?")
        ev = await stt.recognize(frame)
        return ev.alternatives[0].text.lower()

    text = asyncio.run(run())
    assert "help" in text and "order" in text, text


def test_unspeakable_text_does_not_raise(models):
    tts, _ = models
    frame = asyncio.run(synth(tts, "తెలుగు"))
    assert frame.samples_per_channel / frame.sample_rate <= 0.05
