package com.meeting.srt.p2p

import android.content.Context
import kotlinx.coroutines.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Combines 50ms STUN NAT detection + 250ms head start for raw Direct STUN UDP,
 * with automatic WebRTC DataChannel + TURN fallback so it never hangs on Symmetric NAT.
 */
class SrtAutoTunnel(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private val stopped = AtomicBoolean(false)
    private val winnerPicked = AtomicBoolean(false)
    private val rtcStarted = AtomicBoolean(false)
    private val udpFailed = AtomicBoolean(false)
    private val rtcFailed = AtomicBoolean(false)

    @Volatile private var udpTunnel: SrtDirectUdpTunnel? = null
    @Volatile private var rtcTunnel: SrtP2PTunnel? = null
    @Volatile private var headStartJob: Job? = null
    private val tunnelLock = Any()

    fun start(
        signalingUrl: String,
        room: String,
        displayName: String,
        bitrateBps: Long,
        onReady: (localPort: Int) -> Unit,
        onError: (String) -> Unit,
        onLog: (String) -> Unit
    ) {
        stopped.set(false)
        winnerPicked.set(false)
        rtcStarted.set(false)
        udpFailed.set(false)
        rtcFailed.set(false)

        val baseId = "android-" + UUID.randomUUID().toString().take(8)
        val udp = SrtDirectUdpTunnel(scope)
        udpTunnel = udp

        fun launchWebRtcFallback() {
            if (stopped.get() || winnerPicked.get()) return
            if (!rtcStarted.compareAndSet(false, true)) return

            onLog("AutoTunnel: starting WebRTC+TURN backup...")
            val rtc = SrtP2PTunnel(context, scope)
            synchronized(tunnelLock) {
                if (stopped.get() || winnerPicked.get()) {
                    rtc.stop()
                    return
                }
                rtcTunnel = rtc
            }
            rtc.start(
                signalingUrl = signalingUrl,
                room = room,
                displayName = displayName,
                bitrateBps = bitrateBps,
                peerIdOverride = "$baseId-rtc",
                onReady = { port ->
                    if (winnerPicked.compareAndSet(false, true)) {
                        headStartJob?.cancel()
                        udpTunnel?.stop()
                        udpTunnel = null
                        onLog("AutoTunnel: WebRTC+TURN won (raw UDP was blocked/slower)")
                        onReady(port)
                    } else {
                        rtc.stop()
                    }
                },
                onError = { err ->
                    rtcFailed.set(true)
                    if (winnerPicked.get() || udpFailed.get()) {
                        onError(err)
                    }
                },
                onLog = onLog
            )
        }

        udp.start(
            signalingUrl = signalingUrl,
            room = room,
            displayName = displayName,
            peerIdOverride = "$baseId-udp",
            onSymmetricNat = {
                udpFailed.set(true)
                headStartJob?.cancel()
                udp.stop()
                launchWebRtcFallback()
            },
            onOfferSent = {
                // Start 350ms backup timer only after WebSocket + STUN Cone-NAT check complete
                headStartJob?.cancel()
                headStartJob = scope.launch {
                    delay(350)
                    launchWebRtcFallback()
                }
            },
            onReady = { port ->
                if (winnerPicked.compareAndSet(false, true)) {
                    headStartJob?.cancel()
                    rtcTunnel?.stop()
                    rtcTunnel = null
                    onLog("AutoTunnel: Raw Direct STUN UDP won!")
                    onReady(port)
                } else {
                    udp.stop()
                }
            },
            onError = { err ->
                udpFailed.set(true)
                if (winnerPicked.get()) {
                    onError(err)
                } else {
                    // Start WebRTC immediately if UDP failed before 250ms
                    headStartJob?.cancel()
                    launchWebRtcFallback()
                    if (rtcFailed.get()) {
                        onError(err)
                    }
                }
            },
            onLog = onLog
        )
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        synchronized(tunnelLock) {
            headStartJob?.cancel()
            headStartJob = null
            udpTunnel?.stop()
            udpTunnel = null
            rtcTunnel?.stop()
            rtcTunnel = null
        }
    }
}
