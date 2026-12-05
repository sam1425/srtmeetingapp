package com.meeting.srt.p2p

import kotlinx.coroutines.*
import okhttp3.*
import org.json.JSONObject
import java.net.*
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class SrtDirectUdpTunnel(
    private val scope: CoroutineScope
) {
    private val punchMagic = "SRTPUNCH".toByteArray(Charsets.US_ASCII)

    private val httpClient get() = SignalingHttpClient.instance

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
        peerIdOverride: String? = null,
        onSymmetricNat: (() -> Unit)? = null,
        onOfferSent: (() -> Unit)? = null,
        onReady: (localPort: Int) -> Unit,
        onError: (String) -> Unit,
        onLog: (String) -> Unit
    ) {
        stopped.set(false)
        readyFired.set(false)
        punched.set(false)

        val peerId = peerIdOverride ?: ("android-" + UUID.randomUUID().toString().take(8))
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
                                    startStunAndOffer(ws, onSymmetricNat, onOfferSent, onError, onLog)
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
                            val localIp = json.optString("localIp", "")
                            val localPort = json.optInt("localPort", 0)
                            if (ip.isNotEmpty() && port > 0) {
                                onLog("DirectUDP: host STUN=$ip:$port LAN=$localIp:$localPort")
                                startPunchAndForward(ip, port, localIp, localPort, onReady, onError, onLog)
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
                    if (!readyFired.get()) {
                        onError("Signaling failed: ${t.message ?: "connection error"}")
                    }
                }
            }
        })
    }

    private fun startStunAndOffer(
        ws: WebSocket,
        onSymmetricNat: (() -> Unit)?,
        onOfferSent: (() -> Unit)?,
        onError: (String) -> Unit,
        onLog: (String) -> Unit
    ) {
        try {
            val sock = DatagramSocket()
            extSocket = sock
            val res = discoverPublicAddrAndNat(sock)
            if (res == null) {
                onError("DirectUDP: STUN discovery failed")
                return
            }
            if (res.isSymmetric && onSymmetricNat != null) {
                onLog("DirectUDP: Symmetric NAT detected (${res.port} != ${res.altPort}), switching to WebRTC+TURN")
                onSymmetricNat.invoke()
                return
            }
            val localIp = getLocalIpAddress()
            val localPort = sock.localPort
            onLog("DirectUDP: Cone NAT STUN=${res.ip}:${res.port} LAN=$localIp:$localPort")
            ws.send(JSONObject().apply {
                put("type", "udp_offer")
                put("ip", res.ip)
                put("port", res.port)
                if (localIp != null) {
                    put("localIp", localIp)
                    put("localPort", localPort)
                }
            }.toString())
            onOfferSent?.invoke()
        } catch (e: Exception) {
            if (!stopped.get()) onError("DirectUDP init failed: ${e.message}")
        }
    }

    private fun startPunchAndForward(
        pcIp: String,
        pcPort: Int,
        pcLocalIp: String,
        pcLocalPort: Int,
        onReady: (localPort: Int) -> Unit,
        onError: (String) -> Unit,
        onLog: (String) -> Unit
    ) {
        val ext = extSocket ?: return
        try { ext.soTimeout = 0 } catch (_: Exception) {}
        val local = try {
            DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        } catch (e: Exception) {
            onError("Local UDP socket failed: ${e.message}")
            return
        }
        localSocket = local
        val stunTarget = InetSocketAddress(InetAddress.getByName(pcIp), pcPort)
        val lanTarget = if (pcLocalIp.isNotEmpty() && pcLocalPort > 0) {
            InetSocketAddress(InetAddress.getByName(pcLocalIp), pcLocalPort)
        } else null
        pcAddr = stunTarget

        // Punch loop + NAT keepalive (tries both STUN and LAN)
        jobs += scope.launch(Dispatchers.IO) {
            var attempts = 0
            while (isActive && !stopped.get() && !punched.get() && attempts < 60) {
                try {
                    ext.send(DatagramPacket(punchMagic, punchMagic.size, stunTarget))
                    if (lanTarget != null) {
                        ext.send(DatagramPacket(punchMagic, punchMagic.size, lanTarget))
                    }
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
                val dest = pcAddr ?: stunTarget
                try {
                    ext.send(DatagramPacket(punchMagic, punchMagic.size, dest))
                } catch (_: Exception) {}
            }
        }

        // External UDP -> Local RootEncoder
        jobs += scope.launch(Dispatchers.IO) {
            val buf = ByteArray(2048)
            val pkt = DatagramPacket(buf, buf.size)
            val sendPkt = DatagramPacket(buf, 0)
            while (isActive && !stopped.get()) {
                try {
                    ext.receive(pkt)
                    if (isPunchPacket(buf, pkt.offset, pkt.length)) {
                        if (punched.compareAndSet(false, true)) {
                            pcAddr = pkt.socketAddress as? InetSocketAddress ?: stunTarget
                            onLog("DirectUDP: P2P hole PUNCHED via ${pkt.socketAddress}! Local SRT -> 127.0.0.1:${local.localPort}")
                            if (readyFired.compareAndSet(false, true)) {
                                onReady(local.localPort)
                            }
                        }
                        continue
                    }
                    val reAddr = rootEncoderAddr ?: continue
                    sendPkt.setData(buf, pkt.offset, pkt.length)
                    sendPkt.socketAddress = reAddr
                    local.send(sendPkt)
                } catch (_: Exception) {
                    if (stopped.get()) break
                }
            }
        }

        // Local RootEncoder -> External UDP
        jobs += scope.launch(Dispatchers.IO) {
            val buf = ByteArray(2048)
            val pkt = DatagramPacket(buf, buf.size)
            val sendPkt = DatagramPacket(buf, 0)
            while (isActive && !stopped.get()) {
                try {
                    local.receive(pkt)
                    rootEncoderAddr = pkt.socketAddress
                    val dest = pcAddr ?: continue
                    sendPkt.setData(buf, pkt.offset, pkt.length)
                    sendPkt.socketAddress = dest
                    ext.send(sendPkt)
                } catch (_: Exception) {
                    if (stopped.get()) break
                }
            }
        }
    }

    private fun isPunchPacket(buf: ByteArray, offset: Int, length: Int): Boolean {
        if (length != punchMagic.size) return false
        for (i in punchMagic.indices) {
            if (buf[offset + i] != punchMagic[i]) return false
        }
        return true
    }

    private data class StunResult(
        val ip: String,
        val port: Int,
        val altPort: Int,
        val isSymmetric: Boolean
    )

    private fun discoverPublicAddrAndNat(sock: DatagramSocket): StunResult? {
        val rng = SecureRandom()
        sock.soTimeout = 600

        fun buildReq(): Pair<ByteArray, ByteArray> {
            val txId = ByteArray(12).also { rng.nextBytes(it) }
            val req = ByteBuffer.allocate(20).apply {
                putShort(0x0001)
                putShort(0x0000)
                putInt(0x2112A442)
                put(txId)
            }.array()
            return req to txId
        }

        val addr1 = try { InetAddress.getByName("stun.cloudflare.com") } catch (_: Exception) { null }
        val addr2 = try { InetAddress.getByName("stun.l.google.com") } catch (_: Exception) { null }
        if (addr1 == null && addr2 == null) return null

        val (req1, tx1) = buildReq()
        val (req2, tx2) = buildReq()
        var first: Pair<String, Int>? = null
        var second: Pair<String, Int>? = null
        val resp = ByteArray(1024)
        val rPkt = DatagramPacket(resp, resp.size)

        repeat(2) {
            if (first == null && addr1 != null) {
                try { sock.send(DatagramPacket(req1, req1.size, addr1, 3478)) } catch (_: Exception) {}
            }
            if (second == null && addr2 != null) {
                try { sock.send(DatagramPacket(req2, req2.size, addr2, 19302)) } catch (_: Exception) {}
            }
            repeat(2) {
                if (first != null && second != null) return@repeat
                try {
                    sock.receive(rPkt)
                    if (first == null) {
                        first = parseStunXorMapped(resp, rPkt.length, tx1)
                    }
                    if (second == null) {
                        second = parseStunXorMapped(resp, rPkt.length, tx2)
                    }
                } catch (_: Exception) {}
            }
            if (first != null && second != null) return@repeat
        }

        val primary = first ?: second ?: return null
        val altPort = second?.second ?: primary.second
        val isSym = (first != null && second != null && first!!.second != second!!.second)
        return StunResult(primary.first, primary.second, altPort, isSym)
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

    private fun getLocalIpAddress(): String? {
        return try {
            val tmp = DatagramSocket()
            tmp.connect(InetAddress.getByName("8.8.8.8"), 80)
            val ip = tmp.localAddress.hostAddress
            tmp.close()
            ip
        } catch (_: Exception) {
            null
        }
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
