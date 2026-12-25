# SRT Meeting App

Low-latency multi-participant camera & microphone streaming from Android into OBS Studio using **SRT (Secure Reliable Transport)** — **works behind CGNAT with zero router port forwarding, zero VPNs, and no custom C++ OBS plugin**.

## Overview

- **Android App (`android/`):** Streams H.264 + AAC over SRT using RootEncoder (`SrtCamera2`), tunneled peer-to-peer via `SrtAutoTunnel`:
  - **50 ms STUN NAT check** detects Cone vs. Symmetric NAT.
  - **Direct STUN UDP** gets a **250 ms head start** for zero-overhead raw UDP hole punching when supported.
  - **WebRTC DataChannel + TURN fallback** (`ordered = false, maxRetransmits = 0`, with a `60 ms` SCTP queue cap) automatically takes over if Symmetric NAT or a firewall blocks raw UDP.
- **Signaling Worker (`signaling-worker/`):** Lightweight Cloudflare Worker + SQLite Durable Object (`MeetingRoom`) using WebSocket hibernation. Only exchanges tiny SDP/ICE/STUN JSON handshakes — **zero video or audio passes through Cloudflare**.
- **PC Bridge (`pc-bridge/`):** Standalone Go binary (`pion/webrtc/v4`, `gorilla/websocket`, `goobs`) that receives incoming P2P SRT streams and automatically creates/removes `SRT - <name>` (`ffmpeg_source`) inputs in OBS via **OBS WebSocket v5** (built into OBS 28+).

## Project Structure

```
├── android/              # Android app (Kotlin, Jetpack Compose, RootEncoder, WebRTC)
├── pc-bridge/            # Go P2P bridge & OBS WebSocket controller
│   ├── main.go           # CLI flags & entrypoint
│   ├── peer.go           # WebRTC DataChannel <-> local OBS UDP bridge + path logger
│   ├── direct_udp.go     # Raw STUN-punched UDP <-> local OBS UDP bridge
│   ├── obs.go            # OBS WebSocket v5 source lifecycle (auto / --static)
│   ├── signaling.go      # WebSocket signaling client with auto-reconnect
│   └── run-pc.sh         # Builds (if needed) and runs srt-bridge
├── signaling-worker/     # Cloudflare Worker + Durable Object WebSocket signaling
├── scripts/
│   └── TestUdpPunch.java # Single-file Java 11+ external UDP punch + ffmpeg test sender
└── docs/                 # Architecture & specification documents
```

## Quick Start

### 1. Deploy Signaling Worker (one-time, free tier)

```bash
npx wrangler deploy --config signaling-worker/wrangler.toml
```

### 2. Enable OBS WebSocket & Start PC Bridge

1. In OBS Studio (28+), open **Tools → WebSocket Server Settings**, enable the WebSocket server (default port `4455`), and create/select your target scene (default: `Meeting`).
2. Run the PC bridge:

```bash
./pc-bridge/run-pc.sh
```

Useful flags:
- `--signal wss://<your-worker>.workers.dev/ws` (defaults to `wss://srt-meeting.sadasipa.workers.dev/ws`)
- `--room <code >` (default: `meeting`)
- `--scene <name>` (default: `Meeting`)
- `--latency <ms>` (default: `120`)
- `--static` (keep OBS sources in the scene after participants disconnect)
- `--obs-password <pass>` (or `OBS_WS_PASSWORD` env var)

### 3. Build & Install Android Client

Open `android/` in Android Studio or run:

```bash
cd android && ./gradlew installDebug
```

Normal users only need to set **Room Code** and **Display Name** in Settings. Toggle **Developer Options** at the bottom of Settings to inspect/change the **Cloudflare Signaling Worker URL** or toggle **Prefer Direct STUN UDP**.

## External UDP Punch Test

To test whether your PC's CGNAT allows inbound UDP hole punching from an external server (e.g., Google Cloud Shell / Compute Engine with Java 11+ and `ffmpeg`):

```bash
java scripts/TestUdpPunch.java wss://srt-meeting.sadasipa.workers.dev/ws meeting
```

## Documentation

- [P2P CGNAT Architecture](docs/p2p_architecture.md) — `SrtAutoTunnel`, Direct STUN UDP vs. WebRTC DataChannel/TURN, and `pc-bridge` design
- [Testing and Mutation Testing](docs/TESTING.md) — routine checks and local Go mutation testing
- [Security Guidelines](docs/SECURITY.md) — deployment boundaries and release requirements
- [Android Client Specification](docs/android_client_specification.md) — RootEncoder setup, profiles, and UI
- [Design Updates](docs/design_updates.md) — UI/UX changes
- [Legacy OBS C++ Plugin Specification](docs/obs_srt_meeting_specification.md) — historical reference for the previous C++ broker

## License

GPLv2 — see [LICENSE](LICENSE).
