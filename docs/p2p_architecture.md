# P2P CGNAT Architecture

## Problem

When the OBS host sits behind **CGNAT** (no public IPv4, no router port forwarding) and mobile participants are on non-technical networks (no Tailscale/VPN setup), direct inbound SRT connections to the OBS PC fail.

## Solution: SRT Tunneled Over P2P (`SrtAutoTunnel`)

Rather than switching to WebRTC media codecs (which degrade poorly on lossy mobile networks) or routing video through a distant VPS, **SRT Meeting App** keeps **SRT** end-to-end and tunnels SRT's UDP datagrams peer-to-peer:

```
Android (RootEncoder SrtCamera2)
   │  srt://127.0.0.1:<localPort>/publish:<name>
   ▼
SrtAutoTunnel (Android)
   ├── 50ms 2-STUN NAT check (stun.cloudflare.com + stun.l.google.com)
   ├── [Cone NAT]  250ms head start -> SrtDirectUdpTunnel (raw STUN UDP)
   └── [Backup / Symmetric NAT] -> SrtP2PTunnel (WebRTC DataChannel + TURN)
   │
   │  (Signaling only via Cloudflare Worker WebSocket)
   ▼
pc-bridge (Go: direct_udp.go / peer.go)
   │  127.0.0.1:<10001..10100>
   ▼
OBS Studio ffmpeg_source (srt://127.0.0.1:<port>?mode=listener&latency=120000)
   managed via OBS WebSocket v5 (obs.go)
```

## Components

### 1. Signaling Worker (`signaling-worker/`)
- Cloudflare Worker + SQLite Durable Object (`MeetingRoom`) using WebSocket hibernation.
- Rooms are isolated by `?room=<code >` and roles (`host` vs `client`).
- Relays `udp_offer` / `udp_answer` (for Direct STUN UDP) and `offer` / `answer` / `ice` (for WebRTC DataChannel) between `host` and `client`.

### 2. Android P2P Tunnels (`android/app/src/main/java/com/meeting/srt/p2p/`)
- **`SrtAutoTunnel.kt`:** Races `SrtDirectUdpTunnel` (`$id-udp`) and `SrtP2PTunnel` (`$id-rtc`).
  - Queries two STUN servers from the same `DatagramSocket`. If mapped ports differ (Symmetric NAT), Direct UDP is skipped immediately.
  - Otherwise Direct UDP gets a 250 ms head start before WebRTC+TURN starts in parallel. Whichever opens first cancels the other.
- **`SrtDirectUdpTunnel.kt`:** Exchanges STUN + LAN `ip:port`, punches with `SRTPUNCH`, and forwards raw UDP datagrams to RootEncoder's loopback socket.
- **`SrtP2PTunnel.kt`:** Opens an unordered, unreliable WebRTC `DataChannel` (`ordered = false, maxRetransmits = 0`) with STUN + Metered TURN fallback. Drops excess outgoing packets when `dc.bufferedAmount()` exceeds `max(16 KB, bitrateBps * 60ms / 8000)` to prevent SCTP bufferbloat.

### 3. PC Bridge (`pc-bridge/`)
- **`peer.go` & `direct_udp.go`:** Handle both `offer` (WebRTC) and `udp_offer` (raw STUN UDP) simultaneously, allocating ports from `PortPool(10001..10100)` and logging `relayed=true/false` for WebRTC connections.
- **`obs.go`:** Connects to OBS WebSocket v5 (`goobs`), creates the target scene if missing, and manages `SRT - <name>` `ffmpeg_source` inputs (`mode=listener`). Tracks `sourcePort[name]` so closing a losing race tunnel never removes the winning tunnel's OBS source.
