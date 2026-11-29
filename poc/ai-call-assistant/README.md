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

## Voice server (optional, proof)

Calls can be answered through a LiveKit agent on your own server, reached only over Tailscale (see `server/CONTRACT.md`). Add both to `local.properties` and rebuild:

```
VOICE_SERVER_TOKEN_URL=http://<tailscale-ip>:7890/token
VOICE_SERVER_SECRET=<APP_SECRET from the server .env>
```

Both blank (the default) means the bridge is never created and calls behave exactly as in v1.1.0. `http://` and `ws://` are accepted only for Tailscale hosts (100.64.0.0/10 or `*.ts.net`); anything else needs `https://`. If the agent has not said it is ready when the call is answered, or the token request fails, that call uses the on-device AI. The server address and secret are embedded in the APK, so never share a build that has them set.

## Shizuku after a reboot

The assistant works on any network (Wi-Fi, mobile data, or none in Offline mode). Wi-Fi is only needed to start Shizuku through Wireless debugging after a reboot. Without Wi-Fi, start it over USB: `adb shell sh /storage/emulated/0/Android/data/moe.shizuku.privileged.api/start.sh`. Once started, it keeps working when Wi-Fi is off. If Shizuku stops while the assistant is on, the app posts an "AI answering paused" notification; until Shizuku is restarted, calls ring as normal.
