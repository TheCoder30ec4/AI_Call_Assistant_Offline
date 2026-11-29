# AI Call Assistant: Android app

This folder is the Android app. Setup, usage, build instructions and licenses are in the
[main README](../../README.md).

Quick reference:

```sh
./get_models.sh ~/ai-call-assistant-models     # download the models (~2.8 GB)
./gradlew test assembleDebug                    # debug build
./gradlew test lintRelease assembleRelease      # release build (needs keystore.properties)
./push_models.sh ~/ai-call-assistant-models     # copy the models to the phone
```

## Online mode (optional)

Offline stays the default. To compare against Groq Cloud (Whisper speech to text, GPT-OSS 20B replies, Orpheus voice "hannah"):

1. Add `GROQ_API_KEY=...` to `local.properties` and rebuild.
2. In the app: Settings → AI engine → Online (Groq).

What leaves the phone in Online mode: the caller's audio (for transcription) and the conversation text (for replies and voice). Recordings and summaries stay on the phone. The key is embedded in the APK and can be extracted, so don't share an APK built with a key.

If there is no network (or a request fails mid-call), the call falls back to the on-device models.

## Shizuku after a reboot

The assistant works on any network (Wi-Fi, mobile data, or none in Offline mode). Wi-Fi is only needed to start Shizuku through Wireless debugging after a reboot. Without Wi-Fi, start it over USB: `adb shell sh /storage/emulated/0/Android/data/moe.shizuku.privileged.api/start.sh`. Once started, it keeps working when Wi-Fi is off. If Shizuku stops while the assistant is on, the app posts an "AI answering paused" notification; until Shizuku is restarted, calls ring as normal.
