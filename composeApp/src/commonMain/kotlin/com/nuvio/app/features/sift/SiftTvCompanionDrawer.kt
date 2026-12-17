package com.nuvio.app.features.sift

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Forward30
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay30
import androidx.compose.material.icons.rounded.SettingsRemote
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.NuvioInputField
import com.nuvio.app.core.ui.NuvioTokens

/**
 * Nuvio Sift Phone ↔ TV Companion Overlay:
 * - Floating mini Now Playing bar while browsing Mobile independently
 * - Enlarged Now Playing Drawer (title, S/E, scrubbable progress, -30s / Play-Pause / +30s / Next / Stop, Open TV Remote, Disconnect)
 * - True TV Remote sheet (circular D-pad wheel, Back, Home, playback controls)
 * - Device selection & manual TV LAN IP entry sheet
 */
@Composable
fun SiftTvCompanionHost(
    isLocalPlayerActive: Boolean,
    modifier: Modifier = Modifier,
) {
    LaunchedEffect(Unit) {
        SiftTvCompanionClient.initialize()
    }
    val state by SiftTvCompanionClient.uiState.collectAsStateWithLifecycle()

    Box(modifier = modifier.fillMaxSize()) {
        // Mini floating Now Playing pill when connected & browsing independently
        AnimatedVisibility(
            visible = !isLocalPlayerActive && state.isConnected && state.sheetMode == SiftTvCompanionClient.SheetMode.NONE,
            enter = fadeIn() + slideInVertically(initialOffsetY = { it }),
            exit = fadeOut() + slideOutVertically(targetOffsetY = { it }),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 78.dp),
        ) {
            val status = state.status ?: return@AnimatedVisibility
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xF012151E))
                    .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(16.dp))
                    .clickable { SiftTvCompanionClient.openNowPlaying() }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.CastConnected,
                    contentDescription = null,
                    tint = Color(0xFF4DA3FF),
                    modifier = Modifier.size(20.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (status.active && status.title.isNotBlank()) status.title else status.deviceName,
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = when {
                            status.active && status.subtitle.isNotBlank() -> "${status.deviceName} · ${status.subtitle}"
                            status.active -> "${status.deviceName} · Playing on TV"
                            else -> "Connected · Tap for TV Remote"
                        },
                        color = Color.White.copy(alpha = 0.68f),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(
                    onClick = { SiftTvCompanionClient.sendCommand("toggle") },
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(
                        imageVector = if (status.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = "Play or pause TV",
                        tint = Color.White,
                    )
                }
                IconButton(
                    onClick = { SiftTvCompanionClient.openTvRemote() },
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.SettingsRemote,
                        contentDescription = "Open TV remote",
                        tint = Color.White.copy(alpha = 0.85f),
                    )
                }
            }
        }

        // Modal scrim + sheet for Device Picker / Now Playing Drawer / TV Remote
        AnimatedVisibility(
            visible = state.sheetMode != SiftTvCompanionClient.SheetMode.NONE,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.65f))
                    .clickable { SiftTvCompanionClient.dismissSheet() },
                contentAlignment = Alignment.BottomCenter,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                        .background(Color(0xFF10131B))
                        .border(
                            1.dp,
                            Color.White.copy(alpha = 0.14f),
                            RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
                        )
                        .clickable(enabled = false) {}
                        .navigationBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                ) {
                    when (state.sheetMode) {
                        SiftTvCompanionClient.SheetMode.DEVICE_PICKER -> TvDevicePickerContent(state = state)
                        SiftTvCompanionClient.SheetMode.NOW_PLAYING -> EnlargedNowPlayingContent(state = state)
                        SiftTvCompanionClient.SheetMode.TV_REMOTE -> TvRemotePadContent(state = state)
                        SiftTvCompanionClient.SheetMode.NONE -> Unit
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetHandle() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .width(40.dp)
                .height(4.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(Color.White.copy(alpha = 0.28f)),
        )
    }
}

@Composable
private fun EnlargedNowPlayingContent(state: SiftTvCompanionClient.CompanionUiState) {
    val status = state.status ?: return
    var scrubMs by remember(status.title) { mutableStateOf<Long?>(null) }
    val displayPos = scrubMs ?: status.positionMs
    val duration = status.durationMs.coerceAtLeast(1L)

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SheetHandle()
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .height(16.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .background(Color(0xFF4DA3FF)),
                )
                Text(
                    text = status.deviceName,
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            IconButton(onClick = { SiftTvCompanionClient.dismissSheet() }, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Rounded.Close, contentDescription = "Close", tint = Color.White.copy(alpha = 0.7f))
            }
        }

        // Open TV remote button
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.White.copy(alpha = 0.10f))
                    .border(1.dp, Color.White.copy(alpha = 0.18f), RoundedCornerShape(10.dp))
                    .clickable { SiftTvCompanionClient.openTvRemote() }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(Icons.Rounded.SettingsRemote, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                Text("Open TV remote", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color.White.copy(alpha = 0.08f))
                    .clickable { SiftTvCompanionClient.openDevicePicker() }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Switch TV", color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp)
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = if (status.active && status.title.isNotBlank()) status.title else "Browsing Nuvio TV",
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (status.active && status.subtitle.isNotBlank()) {
                Text(
                    text = status.subtitle,
                    color = Color.White.copy(alpha = 0.72f),
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        // Progress bar & scrub-to-seek
        if (status.active && status.durationMs > 0L) {
            Column {
                Slider(
                    value = displayPos.coerceIn(0L, duration).toFloat(),
                    onValueChange = { scrubMs = it.toLong() },
                    onValueChangeFinished = {
                        val target = scrubMs
                        scrubMs = null
                        if (target != null) {
                            SiftTvCompanionClient.sendCommand("seek", target)
                        }
                    },
                    valueRange = 0f..duration.toFloat(),
                    colors = SliderDefaults.colors(
                        thumbColor = Color(0xFF4DA3FF),
                        activeTrackColor = Color(0xFF4DA3FF),
                        inactiveTrackColor = Color.White.copy(alpha = 0.2f),
                    ),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(formatCompanionClock(displayPos), color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp)
                    Text(formatCompanionClock(status.durationMs), color = Color.White.copy(alpha = 0.75f), fontSize = 12.sp)
                }
            }
        }

        // Playback controls: -30s, Play/Pause, +30s, Next, Stop
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { SiftTvCompanionClient.sendCommand("seekby", -30_000L) }) {
                Icon(Icons.Rounded.Replay30, contentDescription = "Rewind 30s", tint = Color.White, modifier = Modifier.size(28.dp))
            }
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF2B6CF6))
                    .clickable { SiftTvCompanionClient.sendCommand("toggle") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (status.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = "Play or Pause",
                    tint = Color.White,
                    modifier = Modifier.size(30.dp),
                )
            }
            IconButton(onClick = { SiftTvCompanionClient.sendCommand("seekby", 30_000L) }) {
                Icon(Icons.Rounded.Forward30, contentDescription = "Forward 30s", tint = Color.White, modifier = Modifier.size(28.dp))
            }
            IconButton(
                onClick = { SiftTvCompanionClient.sendCommand("next") },
                enabled = status.hasNextEpisode,
            ) {
                Icon(
                    Icons.Rounded.SkipNext,
                    contentDescription = "Next episode",
                    tint = if (status.hasNextEpisode) Color.White else Color.White.copy(alpha = 0.3f),
                    modifier = Modifier.size(26.dp),
                )
            }
            IconButton(onClick = { SiftTvCompanionClient.sendCommand("stop") }) {
                Icon(Icons.Rounded.Stop, contentDescription = "Stop", tint = Color.White, modifier = Modifier.size(24.dp))
            }
        }

        // Disconnect
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(10.dp))
                .background(Color.White.copy(alpha = 0.08f))
                .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
                .clickable { SiftTvCompanionClient.disconnect() }
                .padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Disconnect", color = Color(0xFFFF8A80), fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun TvRemotePadContent(state: SiftTvCompanionClient.CompanionUiState) {
    val status = state.status
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SheetHandle()
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .height(16.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .background(Color(0xFF4DA3FF)),
                )
                Text(
                    text = status?.deviceName ?: "TV Remote",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Now Playing",
                    color = Color(0xFF8AB4F8),
                    fontSize = 13.sp,
                    modifier = Modifier.clickable { SiftTvCompanionClient.openNowPlaying() },
                )
                IconButton(onClick = { SiftTvCompanionClient.dismissSheet() }, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Rounded.Close, contentDescription = "Close", tint = Color.White.copy(alpha = 0.7f))
                }
            }
        }

        // Circular D-pad wheel (Up / Down / Left / Right / OK)
        Box(
            modifier = Modifier
                .size(216.dp)
                .clip(CircleShape)
                .background(Color(0xFF1F2633))
                .border(1.dp, Color.White.copy(alpha = 0.14f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            IconButton(
                onClick = { SiftTvCompanionClient.sendCommand("dpad_up") },
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp).size(52.dp),
            ) {
                Icon(Icons.Rounded.KeyboardArrowUp, contentDescription = "Up", tint = Color.White, modifier = Modifier.size(30.dp))
            }
            IconButton(
                onClick = { SiftTvCompanionClient.sendCommand("dpad_down") },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp).size(52.dp),
            ) {
                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "Down", tint = Color.White, modifier = Modifier.size(30.dp))
            }
            IconButton(
                onClick = { SiftTvCompanionClient.sendCommand("dpad_left") },
                modifier = Modifier.align(Alignment.CenterStart).padding(start = 10.dp).size(52.dp),
            ) {
                Icon(Icons.Rounded.KeyboardArrowLeft, contentDescription = "Left", tint = Color.White, modifier = Modifier.size(30.dp))
            }
            IconButton(
                onClick = { SiftTvCompanionClient.sendCommand("dpad_right") },
                modifier = Modifier.align(Alignment.CenterEnd).padding(end = 10.dp).size(52.dp),
            ) {
                Icon(Icons.Rounded.KeyboardArrowRight, contentDescription = "Right", tint = Color.White, modifier = Modifier.size(30.dp))
            }
            Box(
                modifier = Modifier
                    .size(76.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF2B3447))
                    .border(1.dp, Color.White.copy(alpha = 0.2f), CircleShape)
                    .clickable { SiftTvCompanionClient.sendCommand("dpad_ok") },
                contentAlignment = Alignment.Center,
            ) {
                Text("OK", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
        }

        // Back & Home buttons
        Row(
            horizontalArrangement = Arrangement.spacedBy(48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { SiftTvCompanionClient.sendCommand("back") }) {
                Icon(Icons.Rounded.ArrowBack, contentDescription = "Back", tint = Color.White, modifier = Modifier.size(26.dp))
            }
            IconButton(onClick = { SiftTvCompanionClient.sendCommand("home") }) {
                Icon(Icons.Rounded.Home, contentDescription = "Home", tint = Color.White, modifier = Modifier.size(26.dp))
            }
        }

        // Playback strip
        Row(
            horizontalArrangement = Arrangement.spacedBy(36.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { SiftTvCompanionClient.sendCommand("seekby", -30_000L) }) {
                Icon(Icons.Rounded.Replay30, contentDescription = "Rewind 30s", tint = Color.White, modifier = Modifier.size(26.dp))
            }
            IconButton(onClick = { SiftTvCompanionClient.sendCommand("toggle") }) {
                Icon(
                    imageVector = if (status?.isPlaying == true) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = "Play or Pause",
                    tint = Color.White,
                    modifier = Modifier.size(32.dp),
                )
            }
            IconButton(onClick = { SiftTvCompanionClient.sendCommand("seekby", 30_000L) }) {
                Icon(Icons.Rounded.Forward30, contentDescription = "Forward 30s", tint = Color.White, modifier = Modifier.size(26.dp))
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
    }
}

@Composable
private fun TvDevicePickerContent(state: SiftTvCompanionClient.CompanionUiState) {
    var addressInput by remember { mutableStateOf(state.connectedAddress ?: "") }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SheetHandle()
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Connect to Nuvio TV", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            IconButton(onClick = { SiftTvCompanionClient.dismissSheet() }, modifier = Modifier.size(30.dp)) {
                Icon(Icons.Rounded.Close, contentDescription = "Close", tint = Color.White.copy(alpha = 0.7f))
            }
        }
        Text(
            text = "Find your TV's Wi-Fi address under Nuvio TV → Settings → Nuvio Sift → Phone Companion.",
            color = Color.White.copy(alpha = 0.72f),
            fontSize = 12.sp,
        )

        if (state.savedDevices.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                state.savedDevices.forEach { device ->
                    val isCurrent = state.connectedAddress == device.address
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isCurrent) Color(0xFF1F3252) else Color.White.copy(alpha = 0.07f))
                            .clickable { SiftTvCompanionClient.connect(device.address) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(Icons.Rounded.Tv, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(device.name, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Text(device.address, color = Color.White.copy(alpha = 0.65f), fontSize = 12.sp)
                        }
                        IconButton(
                            onClick = { SiftTvCompanionClient.removeSavedDevice(device.address) },
                            modifier = Modifier.size(30.dp),
                        ) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Forget TV", tint = Color.White.copy(alpha = 0.6f))
                        }
                    }
                }
            }
        }

        NuvioInputField(
            value = addressInput,
            onValueChange = { addressInput = it },
            placeholder = "Enter TV address (e.g. 192.168.1.42)",
            shape = RoundedCornerShape(NuvioTokens.Radius.lg),
        )

        if (!state.errorMessage.isNullOrBlank()) {
            Text(
                text = state.errorMessage,
                color = Color(0xFFFF8A80),
                fontSize = 12.sp,
            )
        }

        Button(
            onClick = { SiftTvCompanionClient.connect(addressInput) },
            enabled = !state.isConnecting && addressInput.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (state.isConnecting) "Connecting…" else "Connect to TV")
        }
    }
}

private fun formatCompanionClock(ms: Long): String {
    val totalSec = (ms / 1_000L).coerceAtLeast(0L)
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    val mm = m.toString().padStart(2, '0')
    val ss = s.toString().padStart(2, '0')
    return if (h > 0L) "$h:$mm:$ss" else "$mm:$ss"
}
