# Phone ↔ voice server contract (v2 proof)

Source of truth for `server/` and `poc/ai-call-assistant/`. Change it only through the orchestrator.

## Topology
```
cellular call ⇄ Shizuku helper (ShellAudioService) ⇄ app (LiveKitBridge) ⇄ Tailscale ⇄ server
                 openCallerStream() / playSpeech()                          livekit-server + agent + token server
```
Everything runs on the user's own server, reached only over Tailscale (WireGuard-encrypted). Nothing listens on a public interface.

## 1. Token endpoint (token server)
`POST http://<server-tailscale-ip>:7890/token`

- **Auth:** header `Authorization: Bearer <APP_SECRET>`. Compare in constant time. Missing or wrong → `401` with no body detail.
- **Request body:** JSON `{"owner": "Varun", "contact": "Ravi Kumar"}`.
  - `owner`: non-empty string, ≤ 64 chars. This is the name the AI says.
  - `contact`: string ≤ 64 chars, or `null` (number not saved).
  - Bad JSON, a missing `owner` or an over-long field → `400`. Body larger than 4 KB → `413`.
- **Response `200`:** `{"url": "ws://<server-tailscale-ip>:7880", "token": "<jwt>", "room": "call-<12 random hex>"}`.
  - `url` is `LIVEKIT_PUBLIC_URL` from the server env.
  - The token is for identity `phone`, that room only. Grants: `room_join`, `can_publish`, `can_subscribe`, `can_publish_data`. TTL 30 minutes.
  - The token dispatches the agent (`agent_name` = `call-assistant`) into the room. Dispatch metadata is JSON `{"owner": ..., "contact": ...}`, done through the token's room configuration.
- Any other path or method → `404`. Each request logs only status and latency; never owner or contact names.
- Stdlib `http.server` (`ThreadingHTTPServer`) plus `livekit-api` for the JWT. No web framework.

## 2. Room and media
- One fresh room per call. The phone is participant `phone`; the agent joins on its own.
- **Phone → agent:** one audio track named `caller`, source microphone. Its content is the cellular caller's voice from `openCallerStream()`, 16 kHz mono PCM16, which the SDK resamples and Opus-encodes. **WebRTC echo cancellation, noise suppression and auto gain must be off** for this track: the audio is already a clean downlink and the AI's voice is never mixed into it.
- **Agent → phone:** the agent's normal audio track. The phone resamples it to 16 kHz mono PCM16 and writes it to `playSpeech()` in chunks of 20–100 ms. It must **never** play on the phone's speaker or earpiece, and the SDK must not change `AudioManager` mode, routing or the speakerphone.
- The helper already records both directions (caller left, AI right), so the recording keeps working with no change.

## 3. Data messages
Reliable data packets, topic `call`, UTF-8 JSON, each with a `type`.

| Direction | `type` | Fields | Meaning |
|---|---|---|---|
| agent → phone | `ready` | – | Models loaded and listening. Sent as soon as the agent is in the room. |
| phone → agent | `answered` | – | The AI picked up. Caller audio is live. The agent speaks the opening line **only after** this. |
| agent → phone | `line` | `role`: `caller` or `ai`, `text` | One finished transcript line, for the call record. |
| agent → phone | `flush` | – | The caller interrupted. The phone calls `stopSpeaking()` at once so queued AI audio is dropped. |
| agent → phone | `hangup` | `reason`: `goodbye` or `silence` | The AI finished its last words. The phone waits until `isSpeaking()` is false (max 8 s), then ends the call. |
| agent → phone | `summary` | `text` | Optional in the proof (milestone 2). |
| phone → agent | `ended` | – | The call ended, or was never answered by the AI. The agent closes and deletes the room. |

Unknown types are ignored on both sides.

## 4. Call timeline
1. **Ringing** (`onCallAdded`, same place as `prepareOpening`): the phone requests a token, connects and publishes `caller` (silence until answered).
2. The agent joins and sends `ready`.
3. **Ring delay expires** and the call is still ringing:
   - The AI answers **only if `ready` has arrived.**
   - Otherwise the app uses the current on-device pipeline. Milestone 2 changes this: the call just rings.
4. **Answered:** the app opens call audio as today, starts the bridge and sends `answered`. The agent says the opening: AI disclosure plus recording notice, using `owner`, and `contact` when set.
5. **Conversation:** LiveKit handles turn-taking and interruption. On interruption the agent sends `flush`.
6. **End:**
   - The agent sends `hangup` after its goodbye, and the phone ends the call. Or the caller hangs up first.
   - Either way the phone sends `ended`, then disconnects.

## 5. Failure rules
| Situation | What the phone does |
|---|---|
| Token request fails, times out (3 s) or returns non-200 | Fall back to the on-device pipeline for this call. |
| Room connect fails, or no `ready` by answer time | Same. Disconnect and send nothing more. |
| Link drops mid-call (room disconnected, no reconnect within 3 s) | Log it, call `Probe.hangUp()`. The call record keeps what it has, with summary "Call ended: connection to the voice server was lost." |
| Server settings blank | Behave exactly like v1.1.0. The bridge is never created. |

| Situation | What the agent does |
|---|---|
| Groq request fails | Says "Sorry, give me a second." once, retries once, then continues listening. |
| TTS gets unspeakable text | Strips it (POC gotcha 5) and pushes 10 ms of silence when nothing is left (gotcha 6). |
| `ended` arrives, or the phone leaves | Shuts the session down and deletes the room. |

## 6. Security
- **Phone side:** `ws://` and `http://` URLs are accepted **only** for Tailscale hosts: `100.64.0.0/10` addresses or names ending in `.ts.net`. Anything else needs `wss://`/`https://`, or the bridge is disabled with a logged reason.
- **Committed files hold no secrets.** That covers LiveKit keys, `APP_SECRET`, the Groq key and real IP addresses. Only `.env.example` placeholders and `local.properties` (git-ignored) hold them.
- **Server ports** bind to `BIND_IP`, the Tailscale IP, never `0.0.0.0`: 7880/tcp (signalling), 7881/tcp (RTC over TCP), 7882/udp (RTC), 7890/tcp (token).
- **livekit-server:** `node_ip` is the Tailscale IP and `use_external_ip` is false. Keys come from env, never dev keys.

## 7. Configuration names
**Server `.env`** (see `server/.env.example`):
- `BIND_IP`
- `LIVEKIT_URL` (agent → server, inside compose: `ws://livekit:7880`)
- `LIVEKIT_PUBLIC_URL` (returned to the phone)
- `LIVEKIT_API_KEY`, `LIVEKIT_API_SECRET`, `APP_SECRET`, `GROQ_API_KEY`
- Optional: `GROQ_MODEL` (default `openai/gpt-oss-20b`), `GROQ_REASONING` (`low`), `SUPERTONIC_VOICE` (`F1`), `SUPERTONIC_MODEL_DIR`, `STT_LANG` (`en`).

**App `local.properties`** (git-ignored; the proof only; milestone 2 moves these into Settings):
- `VOICE_SERVER_TOKEN_URL`, e.g. `http://<tailscale-ip>:7890/token`
- `VOICE_SERVER_SECRET`

Both blank means the bridge is off. `-PnoGroqKey` does not touch them, but public release builds must have them blank.

## 8. File layout
```
server/
  CONTRACT.md            this file (orchestrator-owned)
  pyproject.toml         uv project; deps from plan.md §2 plus pytest
  agent.py               LiveKit agent (CactusSTT, SupertonicTTS, Groq via openai plugin), agent_name "call-assistant"
  token_server.py        §1
  bench.py               fake phone: token → join → wait ready → answered → play WAV turns → median quiet-to-first-audio
  livekit.yaml           livekit-server config with no secrets (keys via LIVEKIT_KEYS env)
  Dockerfile             agent + token server image; downloads Whistle weights at build
  docker-compose.yml     project "voice-agent": livekit, agent, token
  .env.example
  tests/test_voice_roundtrip.py   plan.md Phase 1 check (skips if SUPERTONIC_MODEL_DIR missing)
  tests/test_token_server.py      401 / 400 / 413 / 200, token grants and room
poc/ai-call-assistant/src/main/kotlin/app/offlinevoice/callprobe/LiveKitBridge.kt   §2–§5 on the phone
```
