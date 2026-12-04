package com.meeting.srt.p2p

import kotlinx.coroutines.*
import okhttp3.*
import org.json.JSONObject
import java.net.*
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class SrtDirectUdpTunnel(
    private val scope: CoroutineScope
) {
    private val punchMagic = "SRTPUNCH".toByteArray(Charsets.US_ASCII)

    private val httpClient = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .build()

    private val stopped = AtomicBoolean(false)
    private val readyFired = AtomicBoolean(false)
    private val punched = AtomicBoolean(false)

    private var webSocket: WebSocket? = null
    private var extSocket: DatagramSocket? = null
    private var localSocket: DatagramSocket? = null
    private var jobs = mutableListOf<Job>()

    @Volatile private var pcAddr: InetSocketAddress? = null
    @Volatile private var rootEncoderAddr: SocketAddress? = null

    fun start(
        signalingUrl: String,
        room: String,
        displayName: String,
        onReady: (localPort: Int) -> Unit,
        onError: (String) -> Unit,
        onLog: (String) -> Unit
    ) {
        stopped.set(false)
        readyFired.set(false)
        punched.set(false)

        val peerId = "android-" + UUID.randomUUID().toString().take(8)
        val encRoom = URLEncoder.encode(room.trim(), "UTF-8")
        val encName = URLEncoder.encode(displayName.trim(), "UTF-8")
        val sep = if (signalingUrl.contains("?")) "&" else "?"
        val wsUrl = "${signalingUrl.trim()}${sep}room=$encRoom&role=client&peerId=$peerId&name=$encName"

        onLog("DirectUDP: connecting signaling ($room)...")
        val req = Request.Builder().url(wsUrl).build()

        webSocket = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                onLog("DirectUDP: signaling connected, waiting for OBS host...")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (stopped.get()) return
                try {
                    val json = JSONObject(text)
                    when (json.optString("type")) {
                        "host_online" -> {
                            if (extSocket == null) {
                                scope.launch(Dispatchers.IO) {
                                    startStunAndOffer(ws, onError, onLog)
                                }
                            }
                        }
                        "host_offline" -> {
                            onLog("DirectUDP: OBS host is offline in room '$room'")
                            if (!readyFired.get()) onError("OBS host is offline in room '$room'")
                        }
                        "udp_answer" -> {
                            val ip = json.optString("ip")
                            val port = json.optInt("port", 0)
                            if (ip.isNotEmpty() && port > 0) {
                                onLog("DirectUDP: host STUN endpoint $ip:$port")
                                startPunchAndForward(ip, port, onReady, onError, onLog)
                            }
                        }
                    }
                } catch (e: Exception) {
                    onLog("DirectUDP: signaling parse error: ${e.message}")
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (!stopped.get()) {
                    onLog("DirectUDP: signaling error: ${t.message}")
                    onError("Signaling failed: ${t.message ?: "connection error"}")
                }
            }
        })
    }

    private fun startStunAndOffer(
        ws: WebSocket,
        onError: (String) -> Unit,
        onLog: (String) -> Unit
    ) {
        try {
            val sock = DatagramSocket()
            extSocket = sock
            val mapped = discoverPublicAddr(sock)
            if (mapped == null) {
                onError("DirectUDP: STUN discovery failed")
                return
            }
            onLog("DirectUDP: my STUN endpoint ${mapped.first}:${mapped.second}")
            ws.send(JSONObject().apply {
                put("type", "udp_offer")
                put("ip", mapped.first)
                put("port", mapped.second)
            }.toString())
        } catch (e: Exception) {
            if (!stopped.get()) onError("DirectUDP init failed: ${e.message}")
        }
    }

    private fun startPunchAndForward(
        pcIp: String,
        pcPort: Int,
        onReady: (localPort: Int) -> Unit,
        onError: (String) -> Unit,
        onLog: (String) -> Unit
    ) {
        val ext = extSocket ?: return
        val local = try {
            DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        } catch (e: Exception) {
            onError("Local UDP socket failed: ${e.message}")
            return
        }
        localSocket = local
        val target = InetSocketAddress(InetAddress.getByName(pcIp), pcPort)
        pcAddr = target

        // Punch loop + NAT keepalive
        jobs += scope.launch(Dispatchers.IO) {
            var attempts = 0
            while (isActive && !stopped.get() && !punched.get() && attempts < 60) {
                try {
                    ext.send(DatagramPacket(punchMagic, punchMagic.size, target))
                } catch (_: Exception) {}
                attempts++
                delay(100)
            }
            if (!punched.get() && !stopped.get() && !readyFired.get()) {
                onError("DirectUDP: hole punch timed out (Symmetric NAT?)")
                return@launch
            }
            while (isActive && !stopped.get()) {
                delay(5000)
                try {
                    ext.send(DatagramPacket(punchMagic, punchMagic.size, target))
                } catch (_: Exception) {}
            }
        }

        // External UDP -> Local RootEncoder
        jobs += scope.launch(Dispatchers.IO) {
            val buf = ByteArray(2048)
            val pkt = DatagramPacket(buf, buf.size)
            while (isActive && !stopped.get()) {
                try {
                    ext.receive(pkt)
                    val isPunch = pkt.length == punchMagic.size &&
                        buf.copyOfRange(pkt.offset, pkt.offset + pkt.length).contentEquals(punchMagic)
                    if (isPunch) {
                        if (punched.compareAndSet(false, true)) {
                            onLog("DirectUDP: P2P hole PUNCHED! Local SRT -> 127.0.0.1:${local.localPort}")
                            if (readyFired.compareAndSet(false, true)) {
                                onReady(local.localPort)
                            }
                        }
                        continue
                    }
                    val reAddr = rootEncoderAddr ?: continue
                    local.send(DatagramPacket(buf, pkt.offset, pkt.length, reAddr))
                } catch (_: Exception) {
                    if (stopped.get()) break
                }
            }
        }

        // Local RootEncoder -> External UDP
        jobs += scope.launch(Dispatchers.IO) {
            val buf = ByteArray(2048)
            val pkt = DatagramPacket(buf, buf.size)
            while (isActive && !stopped.get()) {
                try {
                    local.receive(pkt)
                    rootEncoderAddr = pkt.socketAddress
                    val dest = pcAddr ?: continue
                    ext.send(DatagramPacket(buf, pkt.offset, pkt.length, dest))
                } catch (_: Exception) {
                    if (stopped.get()) break
                }
            }
        }
    }

    private fun discoverPublicAddr(sock: DatagramSocket): Pair<String, Int>? {
        val servers = listOf("stun.cloudflare.com" to 3478, "stun.l.google.com" to 19302)
        val rng = SecureRandom()
        sock.soTimeout = 1500
        for ((host, port) in servers) {
            val addr = try { InetAddress.getByName(host) } catch (_: Exception) { continue }
            val txId = ByteArray(12).also { rng.nextBytes(it) }
            val req = ByteBuffer.allocate(20).apply {
                putShort(0x0001)
                putShort(0x0000)
                putInt(0x2112A442)
                put(txId)
            }.array()

            repeat(3) {
                try {
                    sock.send(DatagramPacket(req, req.size, addr, port))
                    val resp = ByteArray(1024)
                    val rPkt = DatagramPacket(resp, resp.size)
                    sock.receive(rPkt)
                    val parsed = parseStunXorMapped(resp, rPkt.length, txId)
                    if (parsed != null) return parsed
                } catch (_: Exception) {}
            }
        }
        return null
    }

    private fun parseStunXorMapped(resp: ByteArray, len: Int, txId: ByteArray): Pair<String, Int>? {
        if (len < 20) return null
        val bb = ByteBuffer.wrap(resp, 0, len)
        if (bb.short.toInt() and 0xFFFF != 0x0101) return null
        val msgLen = bb.short.toInt() and 0xFFFF
        bb.int // cookie
        val respTx = ByteArray(12).also { bb.get(it) }
        if (!respTx.contentEquals(txId)) return null

        val end = minOf(len, 20 + msgLen)
        var offset = 20
        val magic = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)
        while (offset + 4 <= end) {
            val attrType = ((resp[offset].toInt() and 0xFF) shl 8) or (resp[offset + 1].toInt() and 0xFF)
            val attrLen = ((resp[offset + 2].toInt() and 0xFF) shl 8) or (resp[offset + 3].toInt() and 0xFF)
            val valStart = offset + 4
            if (valStart + attrLen > end) break
            if (attrType == 0x0020 && attrLen >= 8 && resp[valStart + 1].toInt() == 0x01) {
                val xport = ((resp[valStart + 2].toInt() and 0xFF) shl 8) or (resp[valStart + 3].toInt() and 0xFF)
                val port = xport xor 0x2112
                val ip = ByteArray(4) { i -> (resp[valStart + 4 + i].toInt() xor magic[i].toInt()).toByte() }
                return InetAddress.getByAddress(ip).hostAddress!! to port
            }
            offset = valStart + ((attrLen + 3) and 3.inv())
        }
        return null
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        jobs.forEach { it.cancel() }
        jobs.clear()
        try { localSocket?.close() } catch (_: Exception) {}
        localSocket = null
        try { extSocket?.close() } catch (_: Exception) {}
        extSocket = null
        rootEncoderAddr = null
        pcAddr = null
        try { webSocket?.close(1000, "Stopped") } catch (_: Exception) {}
        webSocket = null
    }
}
