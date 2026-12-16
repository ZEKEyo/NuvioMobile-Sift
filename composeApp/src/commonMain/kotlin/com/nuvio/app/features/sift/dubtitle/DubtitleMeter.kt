package com.nuvio.app.features.sift.dubtitle

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

/**
 * Nuvio Sift: small quiet chip in the corner of the player while the dubtitle search runs
 * ("Finding dubtitle… 40%" with a thin progress bar), then shows its result briefly and fades out.
 */
@Composable
internal fun DubtitleMeter(
    hidden: Boolean,
    modifier: Modifier = Modifier,
) {
    val meter by DubtitleStatus.meter.collectAsStateWithLifecycle()
    val autoDubActive by AutoDubtitle.isActiveFlow.collectAsStateWithLifecycle()
    var expired by remember { mutableStateOf(false) }

    LaunchedEffect(meter?.done, meter?.text, autoDubActive) {
        expired = false
        if (autoDubActive) {
            expired = true
        } else if (meter?.done == true) {
            delay(RESULT_SHOWN_MS)
            expired = true
        } else if (meter != null) {
            // Hard UI guard: never leave an active progress chip frozen on screen indefinitely.
            delay(STALE_PROGRESS_TIMEOUT_MS)
            expired = true
        }
    }

    val current = meter
    val fraction by animateFloatAsState(
        targetValue = current?.fraction ?: 0f,
        animationSpec = tween(450),
        label = "dubtitleMeter",
    )

    AnimatedVisibility(
        visible = current != null && !expired && !hidden && !autoDubActive,
        enter = fadeIn(tween(250)),
        exit = fadeOut(tween(500)),
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier
                .background(Color(0xB3000000), RoundedCornerShape(12.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (current?.done != true) {
                Box(
                    modifier = Modifier
                        .width(40.dp)
                        .height(3.dp)
                        .background(Color(0x40FFFFFF), RoundedCornerShape(2.dp)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(fraction.coerceIn(0.05f, 1f))
                            .background(Color(0xE65BE38A), RoundedCornerShape(2.dp)),
                    )
                }
            }
            Text(
                text = current?.text.orEmpty(),
                fontSize = 12.sp,
                color = Color(0xEBFFFFFF),
            )
        }
    }
}

private const val RESULT_SHOWN_MS = 4_000L
private const val STALE_PROGRESS_TIMEOUT_MS = 25_000L
