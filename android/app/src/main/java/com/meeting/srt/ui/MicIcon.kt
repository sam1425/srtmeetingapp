package com.meeting.srt.ui

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@Composable
fun MicIcon(isAudioEnabled: Boolean, modifier: Modifier = Modifier) {
    Icon(
        imageVector = if (isAudioEnabled) Icons.Default.Mic else Icons.Default.MicOff,
        contentDescription = if (isAudioEnabled) "Audio Mute" else "Audio Unmute",
        tint = if (isAudioEnabled) Color.White else Color(0xFFF38BA8),
        modifier = modifier.size(24.dp)
    )
}

