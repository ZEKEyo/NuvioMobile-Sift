package com.nuvio.app.features.sift

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Nuvio Sift Flagship #3 — Player overlay for Adult Content Scene Skipping:
 * - Dark screen shield + audio mute with live missed dialogue / AI summary
 * - Skip Intro-style pre-scene prompt (`Skip` / `Hide` / `Show`)
 * - Post-skip "What you missed" dialogue + AI summary card with `Rewind`
 * - In-player `Flag Scene` / `Flag Last 30s` controls when player controls are visible
 */
@Composable
internal fun SiftSceneSkipOverlay(
    controlsVisible: Boolean,
    isInPip: Boolean,
    onSeekTo: (Long) -> Unit,
    onShowToast: (String) -> Unit,
    censorFn: ((String) -> String)?,
    modifier: Modifier = Modifier,
) {
    val ui by SiftSceneSkip.state.collectAsStateWithLifecycle()
    val settings by SiftPreferencesRepository.settings.collectAsStateWithLifecycle()
    if (!ui.enabled || isInPip) return

    Box(modifier = modifier.fillMaxSize()) {
        // 1. Dark Screen / Hide + Mute Shield
        val hidden = ui.hiddenScene
        AnimatedVisibility(
            visible = hidden != null,
            enter = fadeIn(tween(220)),
            exit = fadeOut(tween(260)),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (hidden != null) {
                val remainMs = (hidden.endMs - ui.positionMs).coerceAtLeast(0L)
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFA090B10))
                        .padding(horizontal = 28.dp, vertical = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        modifier = Modifier.widthIn(max = 540.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            text = "${hidden.categoryEnum.label} hidden · ${SiftSceneSkip.formatClock(remainMs)} left",
                            color = Color.White,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = "Audio muted · ${hidden.sourceEnum.label}",
                            color = Color(0xAAFFFFFF),
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center,
                        )
                        ui.activeAiSummary?.let { summary ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color(0x22FFFFFF))
                                    .padding(14.dp),
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = "Scene summary (AI)",
                                        color = Color(0xFF8BE9FD),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                    )
                                    Text(
                                        text = summary,
                                        color = Color.White,
                                        fontSize = 14.sp,
                                        lineHeight = 19.sp,
                                    )
                                }
                            }
                        }
                        if (ui.activeMissedDialogue.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(Color(0x18FFFFFF))
                                    .padding(14.dp),
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = "Dialogue in this scene",
                                        color = Color(0xB8FFFFFF),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    ui.activeMissedDialogue.take(6).forEach { line ->
                                        Text(
                                            text = "• $line",
                                            color = Color(0xEBFFFFFF),
                                            fontSize = 13.sp,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            SceneActionButton(
                                label = "Skip to End",
                                primary = true,
                                onClick = {
                                    SiftSceneSkip.recordManualSkip(hidden, ui.positionMs, settings, censorFn)
                                    onSeekTo(hidden.endMs + 250L)
                                },
                            )
                            SceneActionButton(
                                label = "Show Video",
                                primary = false,
                                onClick = { SiftSceneSkip.dismissSegment(hidden.id) },
                            )
                        }
                    }
                }
            }
        }

        // 2. Pre-Scene / Active Skip Intro-Style Prompt
        val prompt = ui.upcomingPrompt
        AnimatedVisibility(
            visible = prompt != null && hidden == null,
            enter = fadeIn(tween(200)),
            exit = fadeOut(tween(220)),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 20.dp, bottom = if (controlsVisible) 108.dp else 44.dp),
        ) {
            if (prompt != null) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 320.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xE614161D))
                        .border(1.dp, Color(0x40FFFFFF), RoundedCornerShape(16.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Upcoming: ${prompt.categoryEnum.label} · ${SiftSceneSkip.formatClock(prompt.endMs - prompt.startMs)}",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = prompt.note?.takeIf { it.isNotBlank() } ?: prompt.sourceEnum.label,
                        color = Color(0xB3FFFFFF),
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SceneActionButton(
                            label = "Skip",
                            primary = true,
                            onClick = {
                                SiftSceneSkip.recordManualSkip(prompt, ui.positionMs, settings, censorFn)
                                onSeekTo(prompt.endMs + 250L)
                            },
                        )
                        SceneActionButton(
                            label = "Hide",
                            primary = false,
                            onClick = { SiftSceneSkip.hideSegment(prompt.id) },
                        )
                        SceneActionButton(
                            label = "Show",
                            primary = false,
                            onClick = { SiftSceneSkip.dismissSegment(prompt.id) },
                        )
                    }
                }
            }
        }

        // 3. Post-Skip "What You Missed" / AI Summary Card
        val skipped = ui.skippedSummaryCard
        AnimatedVisibility(
            visible = skipped != null && hidden == null,
            enter = fadeIn(tween(200)),
            exit = fadeOut(tween(260)),
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = 18.dp, top = if (controlsVisible) 70.dp else 22.dp),
        ) {
            if (skipped != null) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 360.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xE614161D))
                        .border(1.dp, Color(0x38FFFFFF), RoundedCornerShape(16.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "Skipped ${skipped.segment.categoryEnum.label} (${SiftSceneSkip.formatClock(skipped.segment.endMs - skipped.segment.startMs)})",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    val summary = skipped.aiSummary
                    if (!summary.isNullOrBlank()) {
                        Text(
                            text = summary,
                            color = Color(0xEB8BE9FD),
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                        )
                    } else if (skipped.missedDialogue.isNotEmpty()) {
                        skipped.missedDialogue.take(3).forEach { line ->
                            Text(
                                text = "• $line",
                                color = Color(0xD9FFFFFF),
                                fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else {
                        Text(
                            text = "No spoken dialogue in skipped stretch.",
                            color = Color(0xA6FFFFFF),
                            fontSize = 12.sp,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SceneActionButton(
                            label = "Rewind & Show",
                            primary = false,
                            onClick = {
                                SiftSceneSkip.dismissSegment(skipped.segment.id)
                                SiftSceneSkip.dismissSummaryCard()
                                onSeekTo(skipped.segment.startMs)
                            },
                        )
                        SceneActionButton(
                            label = "Dismiss",
                            primary = false,
                            onClick = { SiftSceneSkip.dismissSummaryCard() },
                        )
                    }
                }
            }
        }

        // 4. In-Player "Flag Scene" / "Flag Last 30s" Pill (shown when controls are open OR while actively flagging)
        val flaggingStart = ui.flaggingStartMs
        AnimatedVisibility(
            visible = (controlsVisible || flaggingStart != null) && hidden == null,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = if (controlsVisible) 66.dp else 20.dp, end = 18.dp),
        ) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xCC12141B))
                    .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(14.dp))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (flaggingStart != null) {
                    val elapsed = (ui.positionMs - flaggingStart).coerceAtLeast(0L)
                    SceneActionButton(
                        label = "End Flag (${SiftSceneSkip.formatClock(elapsed)})",
                        primary = true,
                        onClick = {
                            val saved = SiftSceneSkip.finishFlagging(ui.positionMs)
                            if (saved != null) {
                                onShowToast("Scene flagged (${SiftSceneSkip.formatClock(saved.startMs)}–${SiftSceneSkip.formatClock(saved.endMs)})")
                            }
                        },
                    )
                    SceneActionButton(
                        label = "Cancel",
                        primary = false,
                        onClick = { SiftSceneSkip.cancelFlagging() },
                    )
                } else {
                    SceneActionButton(
                        label = "Flag Scene",
                        primary = false,
                        onClick = {
                            SiftSceneSkip.beginFlagging(ui.positionMs)
                            onShowToast("Flagging scene start — tap End Flag when it finishes")
                        },
                    )
                    SceneActionButton(
                        label = "Flag Last 30s",
                        primary = false,
                        onClick = {
                            val saved = SiftSceneSkip.flagLast30Seconds(ui.positionMs)
                            onShowToast("Flagged ${SiftSceneSkip.formatClock(saved.startMs)}–${SiftSceneSkip.formatClock(saved.endMs)}")
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun SceneActionButton(
    label: String,
    primary: Boolean,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    val bg = if (primary) MaterialTheme.colorScheme.primary else Color(0x2BFFFFFF)
    val fg = if (primary) MaterialTheme.colorScheme.onPrimary else Color.White
    Box(
        modifier = Modifier
            .clip(shape)
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}
