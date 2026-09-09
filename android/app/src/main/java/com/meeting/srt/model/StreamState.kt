package com.meeting.srt

sealed class StreamState {
    data object Idle : StreamState()
    data object Connecting : StreamState()
    data object Streaming : StreamState()
    data object Stopping : StreamState()
    data class Reconnecting(val attempt: Int, val maxAttempts: Int) : StreamState()
}

enum class ConnectionQuality { Good, Fair, Poor }

