/**
 * Cloudflare Worker + Durable Object WebSocket Signaling Server
 * for SRT Meeting App (P2P WebRTC DataChannel signaling).
 *
 * Free-tier compatible (uses SQLite-backed Durable Objects + WebSocket Hibernation API).
 * Zero video/audio ever passes through this worker — only tiny SDP/ICE JSON messages.
 */

import { DurableObject } from "cloudflare:workers";

export class MeetingRoom extends DurableObject {
  async fetch(request) {
    const url = new URL(request.url);

    if (request.headers.get("Upgrade") !== "websocket") {
      return new Response("Expected WebSocket", { status: 426 });
    }

    const role = url.searchParams.get("role") === "host" ? "host" : "client";
    const peerId = (url.searchParams.get("peerId") || crypto.randomUUID()).slice(0, 64);
    const name = (url.searchParams.get("name") || peerId).slice(0, 64);

    // Kick any stale socket for the same host or same client peerId first
    if (role === "host") {
      for (const ws of this.ctx.getWebSockets("host")) {
        try {
          ws.close(1000, "Replaced by new host");
        } catch {}
      }
    } else {
      for (const ws of this.ctx.getWebSockets(`peer:${peerId}`)) {
        try {
          ws.close(1000, "Replaced by reconnecting peer");
        } catch {}
      }
    }

    const pair = new WebSocketPair();
    const [clientWs, serverWs] = Object.values(pair);

    // Tag by role so we can look up host/clients cleanly across hibernation
    this.ctx.acceptWebSocket(serverWs, [role, `peer:${peerId}`]);
    serverWs.serializeAttachment({ role, peerId, name });

    if (role === "host") {
      // Tell all waiting clients the host is online
      const clients = [];
      for (const ws of this.ctx.getWebSockets("client")) {
        const meta = ws.deserializeAttachment();
        if (meta) {
          clients.push({ peerId: meta.peerId, name: meta.name });
        }
        this.safeSend(ws, { type: "host_online" });
      }
      this.safeSend(serverWs, { type: "peers", peers: clients });
    } else {
      const hosts = this.ctx.getWebSockets("host");
      if (hosts.length > 0) {
        this.safeSend(serverWs, { type: "host_online" });
        for (const h of hosts) {
          this.safeSend(h, { type: "peer_joined", peerId, name });
        }
      } else {
        this.safeSend(serverWs, { type: "host_offline" });
      }
    }

    return new Response(null, { status: 101, webSocket: clientWs });
  }

  async webSocketMessage(ws, raw) {
    let msg;
    try {
      msg = JSON.parse(typeof raw === "string" ? raw : new TextDecoder().decode(raw));
    } catch {
      return;
    }

    if (msg.type === "ping") {
      this.safeSend(ws, { type: "pong" });
      return;
    }

    const sender = ws.deserializeAttachment();
    if (!sender) return;

    // Relay signaling payloads (offer, answer, ice)
    const payload = {
      ...msg,
      from: sender.peerId,
      name: sender.name,
    };

    if (sender.role === "client") {
      for (const hostWs of this.ctx.getWebSockets("host")) {
        this.safeSend(hostWs, payload);
      }
    } else if (msg.to) {
      for (const targetWs of this.ctx.getWebSockets(`peer:${msg.to}`)) {
        this.safeSend(targetWs, payload);
      }
    }
  }

  async webSocketClose(ws) {
    this.handleDisconnect(ws);
  }

  async webSocketError(ws) {
    this.handleDisconnect(ws);
  }

  handleDisconnect(ws) {
    const meta = ws.deserializeAttachment();
    if (!meta) return;

    if (meta.role === "host") {
      const remainingHosts = this.ctx.getWebSockets("host").filter((h) => h !== ws);
      if (remainingHosts.length === 0) {
        for (const clientWs of this.ctx.getWebSockets("client")) {
          this.safeSend(clientWs, { type: "host_offline" });
        }
      }
    } else {
      const remainingPeer = this.ctx.getWebSockets(`peer:${meta.peerId}`).filter((p) => p !== ws);
      if (remainingPeer.length === 0) {
        for (const hostWs of this.ctx.getWebSockets("host")) {
          this.safeSend(hostWs, { type: "peer_left", peerId: meta.peerId });
        }
      }
    }
  }

  safeSend(ws, obj) {
    try {
      ws.send(JSON.stringify(obj));
    } catch {}
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    if (url.pathname === "/health") {
      return new Response("ok", { status: 200 });
    }

    if (url.pathname === "/ws") {
      const room = (url.searchParams.get("room") || "default")
        .toLowerCase()
        .replace(/[^a-z0-9_-]/g, "")
        .slice(0, 48) || "default";

      const id = env.ROOMS.idFromName(room);
      const stub = env.ROOMS.get(id);
      return stub.fetch(request);
    }

    return new Response("SRT Meeting Signaling Worker. Connect via /ws?room=<room>&role=host|client", {
      status: 200,
    });
  },
};
