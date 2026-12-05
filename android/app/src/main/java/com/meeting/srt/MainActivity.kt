package com.meeting.srt

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import com.meeting.srt.p2p.SrtAutoTunnel
import com.meeting.srt.p2p.SrtP2PTunnel
import com.meeting.srt.ui.MainScreen
import com.pedro.common.ConnectChecker
import com.pedro.library.srt.SrtCamera2
import com.pedro.library.view.OpenGlView
import com.pedro.library.util.SensorRotationManager
import com.pedro.encoder.input.video.CameraHelper
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : ComponentActivity(), ConnectChecker {

    private var srtCamera2: SrtCamera2? = null
    private var openGlView: OpenGlView? = null
    private var sensorRotationManager: SensorRotationManager? = null
    @Volatile private var isSurfaceReady = false
    @Volatile private var encodersReady = false
    @Volatile private var userRequestedStop = false
    private var isFrontCamera = false

    private val audioManager by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }

    // ── Reactive state ──────────────────────────────────────────────────
    private val activeProfile = mutableStateOf("High")
    val streamState = mutableStateOf<StreamState>(StreamState.Idle)
    val isAudioEnabledState = mutableStateOf(true)
    val logs = mutableStateListOf<String>()
    val allowVerticalState = mutableStateOf(false)
    private val isPortraitState = mutableStateOf(false)
    val connectionQuality = mutableStateOf(ConnectionQuality.Good)

    // ── Connection / form state (survives recomposition) ────────────────
    private var ip by mutableStateOf("wss://srt-meeting.sadasipa.workers.dev/ws")
    private var port by mutableStateOf("meeting")
    private var name by mutableStateOf("Phone1")
    private var selectedProfile by mutableStateOf("High")
    private var latencyMs by mutableStateOf(120)
    private var latencyAuto by mutableStateOf(true)
    private var devMode by mutableStateOf(false)
    private var directUdpMode by mutableStateOf(true)

    private fun dimensionsForProfile(profile: String): Triple<Int, Int, Int> = when (profile) {
        "Medium" -> Triple(854, 480, 1000 * 1024)
        "Low"    -> Triple(640, 360, 500 * 1024)
        else     -> Triple(1280, 720, 2000 * 1024)
    }

    // ── Reconnection & P2P tunnel infrastructure ──────────────────────
    private var p2pTunnel: SrtP2PTunnel? = null
    private var autoTunnel: SrtAutoTunnel? = null
    private var reconnectJob: Job? = null
    @Volatile private var hasStreamStarted = false

    // ── Network quality tracking ────────────────────────────────────────
    private var qualityPollJob: Job? = null
    @Volatile private var lastActualBitrate = 0L
    private fun targetBitrate(): Int = dimensionsForProfile(activeProfile.value).third
    companion object {
        private val dateFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault())
        private const val MAX_RECONNECT_ATTEMPTS = 5
        private const val INITIAL_BACKOFF_MS = 1000L
        private const val MAX_BACKOFF_MS = 15_000L
    }

    private val requestPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val cameraGranted = permissions[Manifest.permission.CAMERA] ?: false
        val audioGranted = permissions[Manifest.permission.RECORD_AUDIO] ?: false
        if (cameraGranted && audioGranted) {
            logMessage("Permissions granted. Starting preview...")
            startCameraPreview()
            checkAudioInputDevices()
        } else {
            logMessage("Permissions denied! Camera and microphone permissions are required.")
            Toast.makeText(this, "Permissions are required for streaming", Toast.LENGTH_LONG).show()
        }
    }

    // ── Audio device management ─────────────────────────────────────────

    private val audioDeviceCallback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                if (addedDevices.any { it.isSource }) {
                    checkAudioInputDevices()
                }
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                if (removedDevices.any { it.isSource }) {
                    checkAudioInputDevices()
                }
            }
        }
    } else null

    private fun isExternalMic(device: AudioDeviceInfo): Boolean {
        if (!device.isSource) return false
        return when (device.type) {
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> true
            else -> false
        }
    }

    private fun checkAudioInputDevices() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val inputs = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val externalMic = inputs.firstOrNull { isExternalMic(it) }
        if (externalMic != null) {
            val typeDesc = when (externalMic.type) {
                AudioDeviceInfo.TYPE_USB_DEVICE -> "USB Audio Device"
                AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Headset"
                AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired 3.5mm Headset"
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth Headset"
                else -> "External Device (${externalMic.type})"
            }
            val devName = externalMic.productName.toString().ifBlank { typeDesc }
            logMessage("Audio input: External microphone detected -> $devName ($typeDesc)")
        } else {
            logMessage("Audio input: Internal microphone (built-in)")
        }
    }

    // ── Lifecycle ───────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

        val view = OpenGlView(this)
        openGlView = view
        srtCamera2 = SrtCamera2(view, this)
        view.setOnTouchListener { _, event ->
            if (event.pointerCount >= 2) {
                try {
                    srtCamera2?.setZoom(event)
                } catch (_: Exception) {}
                true
            } else {
                false
            }
        }

        sensorRotationManager = SensorRotationManager(
            this, /* avoidDuplicated = */ true, /* followUI = */ true
        ) { rotation, _ ->
            srtCamera2?.glInterface?.setRotation(rotation)
        }

        view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                logMessage("Surface created.")
                isSurfaceReady = true
                if (hasPermissions()) startCameraPreview()
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                logMessage("Surface destroyed.")
                isSurfaceReady = false
            }
        })

        setContent {
            MaterialTheme(
                colorScheme = androidx.compose.material3.darkColorScheme(
                    primary = Color(0xFFCBA6F7),
                    secondary = Color(0xFFB4BEFE),
                    background = Color(0xFF1E1E2E),
                    surface = Color(0xFF252538),
                    onBackground = Color(0xFFCDD6F4),
                    onSurface = Color(0xFFBAC2DE)
                )
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    MainScreen(
                        ip = ip,
                        port = port,
                        name = name,
                        selectedProfile = selectedProfile,
                        latencyMs = latencyMs,
                        latencyAuto = latencyAuto,
                        streamState = streamState.value,
                        connectionQuality = connectionQuality.value,
                        isAudioEnabled = isAudioEnabledState.value,
                        allowVertical = allowVerticalState.value,
                        devMode = devMode,
                        directUdpMode = directUdpMode,
                        logs = logs,
                        onIpChange = { ip = it },
                        onPortChange = { port = it },
                        onNameChange = { name = it },
                        onDevModeChange = { devMode = it },
                        onDirectUdpModeChange = { directUdpMode = it },
                        onProfileChange = {
                            selectedProfile = it
                            activeProfile.value = it
                            encodersReady = false
                            val (w, h, br) = dimensionsForProfile(it)
                            logMessage("Selected profile: $it (${w}x${h}, ${br / 1024} Kbps)")
                        },
                        onLatencyMsChange = { latencyMs = it },
                        onLatencyAutoChange = { latencyAuto = it },
                        onAllowVerticalChange = { enabled ->
                            allowVerticalState.value = enabled
                            if (!enabled) {
                                isPortraitState.value = false
                                requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                            }
                        },
                        onToggleStream = { toggleStream(ip, port, name) },
                        onToggleAudio = { toggleAudio() },
                        onSwitchCamera = { switchCamera() },
                        onToggleOrientation = { toggleOrientation() },
                        onLogsClear = { logs.clear() },
                        openGlView = openGlView
                    )
                }
            }
        }

        checkAndRequestPermissions()

        // Keep screen on while connecting / streaming / reconnecting
        lifecycleScope.launch {
            snapshotFlow { streamState.value }.collect { state ->
                val keep = state is StreamState.Connecting ||
                           state is StreamState.Streaming ||
                           state is StreamState.Reconnecting
                if (keep) {
                    window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            audioDeviceCallback?.let {
                audioManager.registerAudioDeviceCallback(it, Handler(Looper.getMainLooper()))
            }
        }
        checkAudioInputDevices()
    }

    override fun onStop() {
        super.onStop()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            audioDeviceCallback?.let {
                audioManager.unregisterAudioDeviceCallback(it)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        sensorRotationManager?.start()
        if (hasPermissions() && srtCamera2?.isStreaming == false && srtCamera2?.isOnPreview == false) {
            startCameraPreview()
        }
    }

    override fun onPause() {
        super.onPause()
        sensorRotationManager?.stop()
        hasStreamStarted = false
        stopQualityPolling()
        cancelReconnect()
        stopTunnels()
        if (srtCamera2?.isStreaming == true) {
            srtCamera2?.stopStream()
        }
        streamState.value = StreamState.Idle
        if (srtCamera2?.isOnPreview == true) {
            srtCamera2?.stopPreview()
        }
        encodersReady = false
    }

    override fun onDestroy() {
        super.onDestroy()
        sensorRotationManager?.stop()
        hasStreamStarted = false
        stopQualityPolling()
        cancelReconnect()
        stopTunnels()
        if (srtCamera2?.isStreaming == true) {
            srtCamera2?.stopStream()
        }
        if (srtCamera2?.isOnPreview == true) {
            srtCamera2?.stopPreview()
        }
        encodersReady = false
    }

    // ── Permissions ────────────────────────────────────────────────────

    private fun hasPermissions(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
               ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun checkAndRequestPermissions() {
        if (!hasPermissions()) {
            requestPermissionsLauncher.launch(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            )
        } else {
            startCameraPreview()
        }
    }

    // ── Camera & encoders ──────────────────────────────────────────────

    private fun prepareEncoders(): Boolean {
        val (w, h, br) = dimensionsForProfile(activeProfile.value)
        if (srtCamera2?.prepareVideo(w, h, 30, br, 0) == true &&
            srtCamera2?.prepareAudio(128 * 1024, 44100, true, true, true) == true) {
            logMessage("Encoders ready: ${w}x${h} @ ${br / 1024} Kbps.")
            return true
        }
        logMessage("Failed to prepare encoders.")
        return false
    }

    private fun startCameraPreview() {
        if (!isSurfaceReady || !hasPermissions()) return
        if (srtCamera2?.isOnPreview == true) return
        try {
            encodersReady = prepareEncoders()
            val facing = if (isFrontCamera) {
                CameraHelper.Facing.FRONT
            } else {
                CameraHelper.Facing.BACK
            }
            srtCamera2?.startPreview(facing)
            logMessage("Camera preview started (facing: $facing).")
        } catch (e: Exception) {
            logMessage("Failed to start preview: ${e.message}")
        }
    }

    // ── Logging ────────────────────────────────────────────────────────

    private fun logMessage(message: String) {
        android.util.Log.d("MainActivity", message)
        runOnUiThread {
            if (logs.size >= 500) {
                logs.removeAt(0)
            }
            logs.add("[${dateFormat.format(Date())}] $message")
        }
    }

    // ── ConnectChecker callbacks ───────────────────────────────────────

    override fun onConnectionStarted(url: String) {
        logMessage("Connecting: $url")
    }

    override fun onConnectionSuccess() {
        logMessage("Connection successful!")
        runOnUiThread {
            if (userRequestedStop) {
                logMessage("Connection succeeded but stop was requested. Stopping stream...")
                lifecycleScope.launch(Dispatchers.IO) {
                    srtCamera2?.stopStream()
                    withContext(Dispatchers.Main) {
                        streamState.value = StreamState.Idle
                    }
                }
                return@runOnUiThread
            }
            streamState.value = StreamState.Streaming
            startQualityPolling()
        }
    }

    override fun onConnectionFailed(reason: String) {
        logMessage("Connection failed: $reason")
        if (userRequestedStop) {
            logMessage("Connection failure ignored: user requested stop.")
            return
        }
        val currentState = streamState.value
        if (currentState is StreamState.Stopping ||
            currentState is StreamState.Idle ||
            currentState is StreamState.Reconnecting) {
            return
        }
        stopQualityPolling()
        lifecycleScope.launch(Dispatchers.IO) {
            srtCamera2?.stopStream()
            withContext(Dispatchers.Main) {
                encodersReady = false
                if (srtCamera2?.isOnPreview == true) {
                    srtCamera2?.stopPreview()
                }
                startCameraPreview()
                if (currentState is StreamState.Connecting) {
                    Toast.makeText(this@MainActivity, "Connection Failed: $reason", Toast.LENGTH_SHORT).show()
                }
                startReconnect()
            }
        }
    }

    override fun onNewBitrate(bitrate: Long) {
        lastActualBitrate = bitrate
    }

    override fun onDisconnect() {
        logMessage("Disconnected from server.")
        if (userRequestedStop) {
            logMessage("Disconnect ignored: user requested stop.")
            return
        }
        val currentState = streamState.value
        if (currentState is StreamState.Stopping ||
            currentState is StreamState.Idle ||
            currentState is StreamState.Reconnecting) {
            return
        }
        stopQualityPolling()
        lifecycleScope.launch(Dispatchers.IO) {
            srtCamera2?.stopStream()
            withContext(Dispatchers.Main) {
                encodersReady = false
                if (srtCamera2?.isOnPreview == true) {
                    srtCamera2?.stopPreview()
                }
                startCameraPreview()
                startReconnect()
            }
        }
    }

    override fun onAuthError() { logMessage("Authentication error.") }
    override fun onAuthSuccess() { logMessage("Authentication successful.") }

    // ── Reconnection ───────────────────────────────────────────────────

    private fun stopTunnels() {
        p2pTunnel?.stop()
        p2pTunnel = null
        autoTunnel?.stop()
        autoTunnel = null
    }

    private fun startP2PAndStream(
        signalingUrl: String,
        roomCode: String,
        sanitizedName: String
    ) {
        hasStreamStarted = true
        stopTunnels()
        val onReady: (Int) -> Unit = { localPort ->
            val latencyParam = if (latencyAuto) "" else "?latency=${latencyMs * 1000}"
            val srtUrl = "srt://127.0.0.1:${localPort}/publish:${sanitizedName}${latencyParam}"
            logMessage("Tunnel ready -> $srtUrl")
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    srtCamera2?.startStream(srtUrl)
                } catch (e: Exception) {
                    logMessage("startStream failed: ${e.message}")
                    withContext(Dispatchers.Main) {
                        if (!userRequestedStop) {
                            Toast.makeText(this@MainActivity, "Stream start failed: ${e.message}", Toast.LENGTH_LONG).show()
                            streamState.value = StreamState.Idle
                            encodersReady = false
                            stopTunnels()
                            startCameraPreview()
                        }
                    }
                }
            }
        }
        val onError: (String) -> Unit = { err ->
            logMessage("Tunnel error: $err")
            lifecycleScope.launch(Dispatchers.Main) {
                if (!userRequestedStop) {
                    Toast.makeText(this@MainActivity, err, Toast.LENGTH_SHORT).show()
                    stopTunnels()
                    if (streamState.value is StreamState.Connecting) {
                        streamState.value = StreamState.Idle
                    } else if (streamState.value is StreamState.Streaming) {
                        onDisconnect()
                    }
                }
            }
        }

        if (directUdpMode) {
            val tunnel = SrtAutoTunnel(this, lifecycleScope)
            autoTunnel = tunnel
            tunnel.start(
                signalingUrl = signalingUrl,
                room = roomCode,
                displayName = sanitizedName,
                bitrateBps = targetBitrate().toLong() + 128_000L,
                onReady = onReady,
                onError = onError,
                onLog = { msg -> logMessage(msg) }
            )
        } else {
            val tunnel = SrtP2PTunnel(this, lifecycleScope)
            p2pTunnel = tunnel
            tunnel.start(
                signalingUrl = signalingUrl,
                room = roomCode,
                displayName = sanitizedName,
                bitrateBps = targetBitrate().toLong() + 128_000L,
                onReady = onReady,
                onError = onError,
                onLog = { msg -> logMessage(msg) }
            )
        }
    }

    private fun startReconnect() {
        if (!hasStreamStarted || userRequestedStop) {
            logMessage("Cannot reconnect: no active session or stop requested.")
            streamState.value = StreamState.Idle
            return
        }
        cancelReconnect()
        reconnectJob = lifecycleScope.launch {
            var attempt = 1
            var backoff = INITIAL_BACKOFF_MS
            while (attempt <= MAX_RECONNECT_ATTEMPTS && isActive && !userRequestedStop) {
                withContext(Dispatchers.Main) {
                    streamState.value = StreamState.Reconnecting(attempt, MAX_RECONNECT_ATTEMPTS)
                }
                logMessage("Reconnect attempt $attempt/$MAX_RECONNECT_ATTEMPTS in ${backoff / 1000}s...")

                var elapsed = 0L
                val step = 100L
                while (elapsed < backoff && isActive && !userRequestedStop) {
                    delay(step)
                    elapsed += step
                }
                if (!isActive || userRequestedStop) break

                if (!encodersReady) {
                    logMessage("Preparing encoders for reconnect...")
                    withContext(Dispatchers.Main) {
                        encodersReady = prepareEncoders()
                    }
                    if (!encodersReady) {
                        logMessage("Reconnect: encoders not ready, waiting next attempt...")
                        attempt++
                        backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
                        continue
                    }
                }

                val sanitizedName = name.trim().replace(" ", "_").filter { it.isLetterOrDigit() || it == '_' }.ifBlank { "Phone1" }
                logMessage("Reconnecting P2P tunnel...")
                startP2PAndStream(ip, port.ifBlank { "meeting" }, sanitizedName)

                var waitMs = 0L
                while (waitMs < 12_000L && isActive && !userRequestedStop) {
                    if (streamState.value is StreamState.Streaming) {
                        logMessage("Reconnection successful!")
                        return@launch
                    }
                    delay(200)
                    waitMs += 200
                }

                if (streamState.value is StreamState.Streaming) {
                    logMessage("Reconnection successful!")
                    return@launch
                }

                attempt++
                backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
            }

            withContext(Dispatchers.Main) {
                if (!userRequestedStop && streamState.value !is StreamState.Streaming) {
                    logMessage("Reconnection failed after $MAX_RECONNECT_ATTEMPTS attempts.")
                    streamState.value = StreamState.Idle
                    encodersReady = false
                    Toast.makeText(this@MainActivity, "Reconnection failed after $MAX_RECONNECT_ATTEMPTS attempts", Toast.LENGTH_LONG).show()
                    startCameraPreview()
                }
            }
        }
    }

    private fun cancelReconnect() {
        reconnectJob?.cancel()
        reconnectJob = null
    }

    // ── Network quality polling ─────────────────────────────────────────

    private fun startQualityPolling() {
        qualityPollJob?.cancel()
        qualityPollJob = lifecycleScope.launch {
            var prevDropped = 0L
            var prevSent = 0L
            while (isActive) {
                delay(4000)
                if (streamState.value !is StreamState.Streaming) break
                val client = srtCamera2?.getStreamClient() ?: break
                val congestion = client.hasCongestion(0.5f)
                val cacheSize = client.getCacheSize()
                val cachePct = if (cacheSize > 0) client.getItemsInCache().toFloat() / cacheSize else 0f
                val dropped = client.getDroppedVideoFrames() + client.getDroppedAudioFrames()
                val sent = client.getSentVideoFrames() + client.getSentAudioFrames()
                val dropDelta = dropped - prevDropped
                val sentDelta = sent - prevSent
                prevDropped = dropped
                prevSent = sent
                val dropRate = if (sentDelta > 0) dropDelta.toFloat() / sentDelta else 0f
                val bitrateRatio = if (targetBitrate() > 0) lastActualBitrate.toFloat() / targetBitrate() else 1f
                connectionQuality.value = when {
                    congestion || dropRate > 0.3f || cachePct > 0.8f || bitrateRatio < 0.3f -> ConnectionQuality.Poor
                    dropRate > 0.05f || cachePct > 0.4f || bitrateRatio < 0.7f -> ConnectionQuality.Fair
                    else -> ConnectionQuality.Good
                }
            }
        }
    }

    private fun stopQualityPolling() {
        qualityPollJob?.cancel()
        qualityPollJob = null
        connectionQuality.value = ConnectionQuality.Good
    }

    // ── Stream control ─────────────────────────────────────────────────

    private fun toggleStream(ip: String, portString: String, name: String) {
        if (srtCamera2 == null) return
        val currentState = streamState.value
        if (currentState is StreamState.Stopping) {
            logMessage("Ignoring tap: transition in progress")
            return
        }

        // Allow immediate tap cancellation during Connecting, Streaming, or Reconnecting
        if (currentState is StreamState.Streaming ||
            currentState is StreamState.Connecting ||
            currentState is StreamState.Reconnecting) {

            logMessage("Stopping/cancelling stream (was state: $currentState)...")
            userRequestedStop = true
            hasStreamStarted = false
            stopQualityPolling()
            cancelReconnect()
            streamState.value = StreamState.Stopping

            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    srtCamera2?.stopStream()
                } catch (e: Exception) {
                    logMessage("Error stopping stream: ${e.message}")
                }
                stopTunnels()
                withContext(Dispatchers.Main) {
                    streamState.value = StreamState.Idle
                    encodersReady = false
                    userRequestedStop = false
                    if (srtCamera2?.isOnPreview == true) {
                        srtCamera2?.stopPreview()
                    }
                    startCameraPreview()
                    logMessage("Stream stopped / connection cancelled.")
                }
            }
            return
        }

        userRequestedStop = false
        if (!encodersReady) {
            logMessage("Encoders not ready, retrying...")
            encodersReady = prepareEncoders()
            if (!encodersReady) {
                Toast.makeText(this, "Failed to prepare encoders", Toast.LENGTH_SHORT).show()
                return
            }
        }

        val roomCode = portString.trim().ifBlank { "meeting" }
        val sanitizedName = name.trim().replace(" ", "_").filter { it.isLetterOrDigit() || it == '_' }
        if (ip.isBlank() || sanitizedName.isBlank()) {
            logMessage("Error: Missing Signaling URL or Display Name")
            Toast.makeText(this, "Please configure Signaling URL and Display Name in Settings", Toast.LENGTH_SHORT).show()
            return
        }

        logMessage("Starting P2P tunnel (room=$roomCode, name=$sanitizedName)...")
        streamState.value = StreamState.Connecting
        startP2PAndStream(ip, roomCode, sanitizedName)
    }

    private fun switchCamera() {
        try {
            srtCamera2?.switchCamera()
            isFrontCamera = !isFrontCamera
            logMessage("Switched camera. isFrontCamera=$isFrontCamera")
        } catch (e: Exception) {
            logMessage("Error switching camera: ${e.message}")
        }
    }

    private fun toggleAudio() {
        if (srtCamera2 == null) return
        if (isAudioEnabledState.value) {
            srtCamera2?.disableAudio()
            isAudioEnabledState.value = false
            logMessage("Audio input muted")
        } else {
            srtCamera2?.enableAudio()
            isAudioEnabledState.value = true
            logMessage("Audio input unmuted")
        }
    }

    private fun toggleOrientation() {
        if (isPortraitState.value) {
            isPortraitState.value = false
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            logMessage("Orientation: landscape")
        } else {
            isPortraitState.value = true
            requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            logMessage("Orientation: portrait")
        }
    }
}
