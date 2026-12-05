package com.meeting.srt.p2p

import android.content.Context
import kotlinx.coroutines.*
import okhttp3.*
import org.json.JSONObject
import org.webrtc.*
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketAddress
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class SrtP2PTunnel(
    private val context: Context,
    private val scope: CoroutineScope
) {
    companion object {
        @Volatile
        private var factoryInitialized = false
        private val initLock = Any()

        private fun ensureFactory(context: Context): PeerConnectionFactory {
            synchronized(initLock) {
                if (!factoryInitialized) {
                    PeerConnectionFactory.initialize(
                        PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                            .createInitializationOptions()
                    )
                    factoryInitialized = true
                }
            }
            return PeerConnectionFactory.builder().createPeerConnectionFactory()
        }

        private fun defaultIceServers(): List<PeerConnection.IceServer> = listOf(
            PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.relay.metered.ca:80").createIceServer(),
            PeerConnection.IceServer.builder("turn:global.relay.metered.ca:80")
                .setUsername("fe959b436ebbd93082da7917")
                .setPassword("+bzKV1MtuU92HZST")
                .createIceServer(),
            PeerConnection.IceServer.builder("turn:global.relay.metered.ca:80?transport=tcp")
                .setUsername("fe959b436ebbd93082da7917")
                .setPassword("+bzKV1MtuU92HZST")
                .createIceServer(),
            PeerConnection.IceServer.builder("turn:global.relay.metered.ca:443")
                .setUsername("fe959b436ebbd93082da7917")
                .setPassword("+bzKV1MtuU92HZST")
                .createIceServer(),
            PeerConnection.IceServer.builder("turns:global.relay.metered.ca:443?transport=tcp")
                .setUsername("fe959b436ebbd93082da7917")
                .setPassword("+bzKV1MtuU92HZST")
                .createIceServer()
        )
    }

    private val httpClient get() = SignalingHttpClient.instance

    private val stopped = AtomicBoolean(false)
    private val readyFired = AtomicBoolean(false)

    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null
    private var webSocket: WebSocket? = null
    private var udpSocket: DatagramSocket? = null
    private var udpJob: Job? = null

    @Volatile
    private var rootEncoderAddr: SocketAddress? = null
    @Volatile
    private var remoteSet = false
    @Volatile
    private var targetBitrateBps: Long = 2_128_000L
    private val pendingIce = mutableListOf<IceCandidate>()
    private val iceLock = Any()

    fun start(
        signalingUrl: String,
        room: String,
        displayName: String,
        bitrateBps: Long = 2_128_000L,
        peerIdOverride: String? = null,
        onReady: (localPort: Int) -> Unit,
        onError: (String) -> Unit,
        onLog: (String) -> Unit
    ) {
        stopped.set(false)
        readyFired.set(false)
        remoteSet = false
        targetBitrateBps = bitrateBps
        synchronized(iceLock) { pendingIce.clear() }

        val peerId = peerIdOverride ?: ("android-" + UUID.randomUUID().toString().take(8))
        val encRoom = URLEncoder.encode(room.trim(), "UTF-8")
        val encName = URLEncoder.encode(displayName.trim(), "UTF-8")
        val sep = if (signalingUrl.contains("?")) "&" else "?"
        val wsUrl = "${signalingUrl.trim()}${sep}room=$encRoom&role=client&peerId=$peerId&name=$encName"

        onLog("P2P: connecting signaling ($room)...")
        val req = Request.Builder().url(wsUrl).build()

        webSocket = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                onLog("P2P: signaling connected, waiting for OBS host...")
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (stopped.get()) return
                try {
                    val json = JSONObject(text)
                    when (json.optString("type")) {
                        "host_online" -> {
                            if (peerConnection == null) {
                                onLog("P2P: OBS host online, starting ICE...")
                                startPeerConnection(onReady, onError, onLog)
                            }
                        }
                        "host_offline" -> {
                            onLog("P2P: OBS host is offline in room '$room'")
                            if (!readyFired.get()) {
                                onError("OBS host is offline in room '$room'")
                            }
                        }
                        "answer" -> {
                            val sdp = json.optString("sdp")
                            if (sdp.isNotEmpty()) {
                                handleAnswer(sdp, onLog)
                            }
                        }
                        "ice" -> {
                            val cand = json.optString("candidate")
                            if (cand.isNotEmpty()) {
                                val sdpMid = json.optString("sdpMid", "")
                                val sdpMLineIndex = json.optInt("sdpMLineIndex", 0)
                                addRemoteIce(IceCandidate(sdpMid, sdpMLineIndex, cand))
                            }
                        }
                    }
                } catch (e: Exception) {
                    onLog("P2P: signaling parse error: ${e.message}")
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (!stopped.get()) {
                    onLog("P2P: signaling error: ${t.message}")
                    if (!readyFired.get()) {
                        onError("Signaling failed: ${t.message ?: "connection error"}")
                    }
                }
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (!stopped.get()) {
                    onLog("P2P: signaling closed ($code)")
                }
            }
        })
    }

    private fun startPeerConnection(
        onReady: (localPort: Int) -> Unit,
        onError: (String) -> Unit,
        onLog: (String) -> Unit
    ) {
        try {
            val f = ensureFactory(context)
            factory = f

            val rtcConfig = PeerConnection.RTCConfiguration(defaultIceServers()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            }

            val pc = f.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    onLog("P2P: ICE state -> $s")
                    if (s == PeerConnection.IceConnectionState.FAILED && !stopped.get()) {
                        onError("P2P ICE connection failed")
                    }
                }
                override fun onIceConnectionReceivingChange(b: Boolean) {}
                override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                override fun onIceCandidate(c: IceCandidate?) {
                    if (c == null || stopped.get()) return
                    sendSignal(JSONObject().apply {
                        put("type", "ice")
                        put("candidate", c.sdp)
                        put("sdpMid", c.sdpMid)
                        put("sdpMLineIndex", c.sdpMLineIndex)
                    })
                }
                override fun onIceCandidatesRemoved(cands: Array<out IceCandidate>?) {}
                override fun onAddStream(s: MediaStream?) {}
                override fun onRemoveStream(s: MediaStream?) {}
                override fun onDataChannel(dc: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
            }) ?: run {
                onError("Failed to create PeerConnection")
                return
            }
            peerConnection = pc

            // Unreliable, unordered DataChannel -> behaves like raw UDP for SRT!
            val dcInit = DataChannel.Init().apply {
                ordered = false
                maxRetransmits = 0
            }
            val dc = pc.createDataChannel("srt", dcInit)
            dataChannel = dc

            dc.registerObserver(object : DataChannel.Observer {
                private val rxBuf = ByteArray(2048)
                private val rxPkt = DatagramPacket(rxBuf, rxBuf.size)

                override fun onBufferedAmountChange(prev: Long) {}
                override fun onStateChange() {
                    val state = dc.state()
                    onLog("P2P: DataChannel -> $state")
                    if (state == DataChannel.State.OPEN && !stopped.get() && readyFired.compareAndSet(false, true)) {
                        startUdpLoop(dc, onReady, onError, onLog)
                    } else if (state == DataChannel.State.CLOSED && !stopped.get()) {
                        onError("P2P DataChannel closed")
                    }
                }

                override fun onMessage(buffer: DataChannel.Buffer) {
                    val target = rootEncoderAddr ?: return
                    val sock = udpSocket ?: return
                    val len = buffer.data.remaining()
                    try {
                        if (len <= rxBuf.size) {
                            buffer.data.get(rxBuf, 0, len)
                            rxPkt.setData(rxBuf, 0, len)
                            rxPkt.socketAddress = target
                            sock.send(rxPkt)
                        } else {
                            val bytes = ByteArray(len)
                            buffer.data.get(bytes)
                            sock.send(DatagramPacket(bytes, bytes.size, target))
                        }
                    } catch (_: Exception) {
                    }
                }
            })

            pc.createOffer(object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription?) {
                    if (desc == null || stopped.get()) return
                    pc.setLocalDescription(object : SdpObserver {
                        override fun onSetSuccess() {
                            sendSignal(JSONObject().apply {
                                put("type", "offer")
                                put("sdp", desc.description)
                            })
                            onLog("P2P: sent SDP offer")
                        }
                        override fun onSetFailure(e: String?) { onError("setLocalDescription failed: $e") }
                        override fun onCreateSuccess(d: SessionDescription?) {}
                        override fun onCreateFailure(e: String?) {}
                    }, desc)
                }
                override fun onCreateFailure(e: String?) { onError("createOffer failed: $e") }
                override fun onSetSuccess() {}
                override fun onSetFailure(e: String?) {}
            }, MediaConstraints())
        } catch (e: Exception) {
            onError("P2P init error: ${e.message}")
        }
    }

    private fun startUdpLoop(
        dc: DataChannel,
        onReady: (localPort: Int) -> Unit,
        onError: (String) -> Unit,
        onLog: (String) -> Unit
    ) {
        try {
            val sock = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
            udpSocket = sock
            val localPort = sock.localPort
            onLog("P2P: local SRT UDP tunnel ready on 127.0.0.1:$localPort")

            udpJob = scope.launch(Dispatchers.IO) {
                val buf = ByteArray(2048)
                val pkt = DatagramPacket(buf, buf.size)
                val maxQueuedMs = 60L
                val maxBufferedBytes = maxOf(16_384L, targetBitrateBps * maxQueuedMs / 8000L)
                var droppedPackets = 0L
                while (isActive && !stopped.get()) {
                    try {
                        sock.receive(pkt)
                        rootEncoderAddr = pkt.socketAddress
                        if (dc.state() == DataChannel.State.OPEN) {
                            if (dc.bufferedAmount() > maxBufferedBytes) {
                                droppedPackets++
                                if (droppedPackets == 1L || droppedPackets % 50L == 0L) {
                                    onLog("P2P: SCTP queue > ${maxBufferedBytes / 1024}KB, dropped $droppedPackets pkts")
                                }
                            } else {
                                val copy = pkt.data.copyOfRange(pkt.offset, pkt.offset + pkt.length)
                                dc.send(DataChannel.Buffer(ByteBuffer.wrap(copy), true))
                            }
                        }
                    } catch (_: Exception) {
                        if (stopped.get()) break
                    }
                }
            }

            onReady(localPort)
        } catch (e: Exception) {
            onError("Local UDP tunnel failed: ${e.message}")
        }
    }

    private fun handleAnswer(sdp: String, onLog: (String) -> Unit) {
        val pc = peerConnection ?: return
        pc.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() {
                onLog("P2P: remote SDP answer set")
                val queued: List<IceCandidate>
                synchronized(iceLock) {
                    remoteSet = true
                    queued = pendingIce.toList()
                    pendingIce.clear()
                }
                queued.forEach { pc.addIceCandidate(it) }
            }
            override fun onSetFailure(e: String?) { onLog("P2P: setRemoteDescription failed: $e") }
            override fun onCreateSuccess(d: SessionDescription?) {}
            override fun onCreateFailure(e: String?) {}
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    private fun addRemoteIce(cand: IceCandidate) {
        synchronized(iceLock) {
            if (!remoteSet) {
                pendingIce.add(cand)
                return
            }
        }
        peerConnection?.addIceCandidate(cand)
    }

    private fun sendSignal(json: JSONObject) {
        webSocket?.send(json.toString())
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        udpJob?.cancel()
        udpJob = null
        try { udpSocket?.close() } catch (_: Exception) {}
        udpSocket = null
        rootEncoderAddr = null
        try { dataChannel?.close() } catch (_: Exception) {}
        dataChannel = null
        try { peerConnection?.close() } catch (_: Exception) {}
        peerConnection = null
        try { factory?.dispose() } catch (_: Exception) {}
        factory = null
        try { webSocket?.close(1000, "Stopped") } catch (_: Exception) {}
        webSocket = null
    }
}
