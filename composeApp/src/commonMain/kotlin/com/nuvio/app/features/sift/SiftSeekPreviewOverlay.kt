package com.nuvio.app.features.sift

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Floating seek-bar scrubbing preview card (live keyframe thumbnail + exact target time + delta).
 * Inspired by Nuvio Enhanced & Nuvio Arc; throttled and memory-bounded for smooth iOS/Android scrubbing.
 */
@Composable
internal fun SiftSeekPreviewOverlay(
    visible: Boolean,
    sourceUrl: String,
    sourceHeaders: Map<String, String>,
    currentPositionMs: Long,
    targetPositionMs: Long,
    durationMs: Long,
    thumbnailsEnabled: Boolean,
    modifier: Modifier = Modifier,
) {
    var thumbBytes by remember(sourceUrl) { mutableStateOf<ByteArray?>(null) }
    var lastRequestedBucket by remember(sourceUrl) { mutableStateOf(-1L) }

    val bucketSec = (targetPositionMs / 2_000L) * 2L
    LaunchedEffect(visible, thumbnailsEnabled, sourceUrl, bucketSec) {
        if (!visible || !thumbnailsEnabled || sourceUrl.isBlank()) return@LaunchedEffect
        if (bucketSec == lastRequestedBucket && thumbBytes != null) return@LaunchedEffect
        delay(180L)
        lastRequestedBucket = bucketSec
        val jpeg = withContext(Dispatchers.Default) {
            runCatching { siftGrabSeekThumbnailJpeg(sourceUrl, sourceHeaders, bucketSec * 1_000L) }.getOrNull()
        }
        if (jpeg != null) {
            thumbBytes = jpeg
        }
    }

    AnimatedVisibility(
        visible = visible && durationMs > 0L,
        enter = fadeIn(tween(120)),
        exit = fadeOut(tween(150)),
        modifier = modifier,
    ) {
        val deltaMs = targetPositionMs - currentPositionMs
        val deltaPrefix = if (deltaMs >= 0L) "+" else "-"
        val deltaClock = SiftSceneSkip.formatClock(if (deltaMs >= 0L) deltaMs else -deltaMs)
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xE6101218))
                .border(1.dp, Color(0x40FFFFFF), RoundedCornerShape(14.dp))
                .padding(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (thumbnailsEnabled) {
                Box(
                    modifier = Modifier
                        .width(176.dp)
                        .height(99.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(Color(0xFF1A1D26)),
                    contentAlignment = Alignment.Center,
                ) {
                    val bytes = thumbBytes
                    if (bytes != null) {
                        AsyncImage(
                            model = bytes,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Text(
                            text = SiftSceneSkip.formatClock(targetPositionMs),
                            color = Color(0x99FFFFFF),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = SiftSceneSkip.formatClock(targetPositionMs),
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "$deltaPrefix$deltaClock",
                    color = Color(0xFF8BE9FD),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}
