package com.meeting.srt.ui

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.util.Locale

private enum class LogCategory(val color: Color, val tag: String) {
    ERROR(Color(0xFFF38BA8), "ERR"),      // Catppuccin Red
    WARN(Color(0xFFFAB387), "WARN"),      // Catppuccin Peach
    SUCCESS(Color(0xFFA6E3A1), "OK"),     // Catppuccin Green
    AUDIO(Color(0xFF89DCEB), "AUDIO"),    // Catppuccin Sky
    VIDEO(Color(0xFFCBA6F7), "VIDEO"),    // Catppuccin Mauve
    NETWORK(Color(0xFF89B4FA), "NET"),    // Catppuccin Blue
    INFO(Color(0xFFCDD6F4), "INFO")       // Catppuccin Text
}

private data class ParsedLog(
    val timestamp: String,
    val message: String,
    val category: LogCategory
)

private fun classifyLog(message: String): LogCategory {
    val lower = message.lowercase(Locale.ROOT)
    return when {
        lower.contains("fail") || lower.contains("error") || lower.contains("denied") -> LogCategory.ERROR
        lower.contains("audio") || lower.contains("microphone") || lower.contains("mic") || lower.contains("headset") -> LogCategory.AUDIO
        lower.contains("camera") || lower.contains("preview") || lower.contains("facing") || lower.contains("surface") || lower.contains("orientation") -> LogCategory.VIDEO
        lower.contains("disconnect") || lower.contains("reconnect") || lower.contains("stopping") ||
                lower.contains("cancelled") || lower.contains("retry") || lower.contains("ignored") || lower.contains("transition") -> LogCategory.WARN
        lower.contains("success") || lower.contains("granted") || lower.contains("encoders ready") -> LogCategory.SUCCESS
        lower.contains("connecting") || lower.contains("srt://") || lower.contains("bitrate") || lower.contains("profile") -> LogCategory.NETWORK
        else -> LogCategory.INFO
    }
}

private fun parseLogLine(line: String): ParsedLog {
    val regex = Regex("^\\[(.*?)\\]\\s*(.*)$")
    val match = regex.find(line)
    return if (match != null) {
        val (time, msg) = match.destructured
        ParsedLog(timestamp = time, message = msg, category = classifyLog(msg))
    } else {
        ParsedLog(timestamp = "", message = line, category = classifyLog(line))
    }
}

@Composable
fun LogsDialog(
    logs: List<String>,
    onClear: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current

    val triggerClearLogs = {
        if (logs.isNotEmpty()) {
            onClear()
            Toast.makeText(context, "Logs cleared", Toast.LENGTH_SHORT).show()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.96f)
                .fillMaxHeight(0.92f),
            shape = RoundedCornerShape(12.dp),
            color = Color(0xFF1E1E2E),
            border = BorderStroke(1.dp, Color(0xFF313244))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                // Compact Header: Title + count + hint on left, Close 'X' on right
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Diagnostics & Logs",
                            color = MaterialTheme.colorScheme.secondary,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                        if (logs.isNotEmpty()) {
                            Surface(
                                color = MaterialTheme.colorScheme.secondary.copy(alpha = 0.2f),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text(
                                    text = "${logs.size}",
                                    color = MaterialTheme.colorScheme.secondary,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                )
                            }
                        }
                        Text(
                            text = "(Hold timestamp to clear)",
                            color = Color(0xFF6C7086),
                            fontSize = 11.sp,
                            fontStyle = FontStyle.Italic
                        )
                    }

                    // Top-right Close 'X' button
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close",
                            tint = Color(0xFFCDD6F4),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }

                // Log viewer pane taking up remaining vertical space
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .background(Color(0xFF11111B), RoundedCornerShape(8.dp))
                        .border(1.dp, Color(0xFF313244), RoundedCornerShape(8.dp))
                        .padding(8.dp)
                ) {
                    val listState = rememberLazyListState()
                    LaunchedEffect(logs.size) {
                        if (logs.isNotEmpty()) {
                            listState.animateScrollToItem(logs.size - 1)
                        }
                    }

                    if (logs.isEmpty()) {
                        Text(
                            text = "No logs yet. Configure connection parameters and start streaming.",
                            color = Color(0xFF7F849C),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(6.dp)
                        )
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            items(logs) { log ->
                                val parsed = remember(log) { parseLogLine(log) }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    if (parsed.timestamp.isNotEmpty()) {
                                        Text(
                                            text = parsed.timestamp,
                                            color = Color(0xFF6C7086),
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            modifier = Modifier
                                                .padding(end = 6.dp, top = 2.dp)
                                                .pointerInput(Unit) {
                                                    detectTapGestures(
                                                        onLongPress = { triggerClearLogs() }
                                                    )
                                                }
                                        )
                                    }
                                    Surface(
                                        color = parsed.category.color.copy(alpha = 0.15f),
                                        shape = RoundedCornerShape(4.dp),
                                        modifier = Modifier.padding(end = 6.dp)
                                    ) {
                                        Text(
                                            text = parsed.category.tag,
                                            color = parsed.category.color,
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 10.sp,
                                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                        )
                                    }
                                    Text(
                                        text = parsed.message,
                                        color = parsed.category.color,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        lineHeight = 15.sp,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                    }

                    // Invisible strip on the left side where timestamps reside for easy long-press clearing
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .fillMaxHeight()
                            .width(85.dp)
                            .pointerInput(Unit) {
                                detectTapGestures(
                                    onLongPress = { triggerClearLogs() }
                                )
                            }
                    )
                }
            }
        }
    }
}
