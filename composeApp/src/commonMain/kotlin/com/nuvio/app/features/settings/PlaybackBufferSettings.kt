package com.nuvio.app.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.player.PlaybackBufferSettings as BufferLimits
import com.nuvio.app.features.player.playbackHeapBufferMaxMb
import com.nuvio.app.features.player.VodCacheSizeMode
import com.nuvio.app.features.player.VodCacheSizing
import com.nuvio.app.features.player.exoNativeMemoryInfo
import com.nuvio.app.features.player.isExoNativeMemorySupported
import com.nuvio.app.features.player.playbackCacheUsableSpaceBytes
import com.nuvio.app.features.player.AndroidPlaybackEngine
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.sift.SiftPreferencesRepository
import com.nuvio.app.isIos
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import com.nuvio.app.features.player.PlayerSettingsUiState

@Composable
internal fun PlaybackBufferSettings(
    isTablet: Boolean,
    settings: PlayerSettingsUiState,
) {
    val siftSettings by remember {
        SiftPreferencesRepository.ensureLoaded()
        SiftPreferencesRepository.settings
    }.collectAsStateWithLifecycle()
    val playbackEnabled = !settings.externalPlayerEnabled
    val exoOptionsEnabled = !isIos && playbackEnabled && settings.androidPlaybackEngine != AndroidPlaybackEngine.Libmpv
    Column(verticalArrangement = Arrangement.spacedBy(if (isTablet) 18.dp else 12.dp)) {
        if (isIos) {
            SettingsSection(
                title = "libmpv Cache & Readahead",
                isTablet = isTablet,
            ) {
                SettingsGroup(isTablet = isTablet) {
                    SettingsSwitchRow(
                        title = "Enable libmpv demuxer cache",
                        description = "Caches upcoming video and audio in memory so variable connections stay smooth without rebuffering.",
                        checked = siftSettings.mpvCacheEnabled,
                        enabled = playbackEnabled,
                        isTablet = isTablet,
                        onCheckedChange = SiftPreferencesRepository::setMpvCacheEnabled,
                    )
                    if (siftSettings.mpvCacheEnabled) {
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsSliderRow(
                            title = "Max forward cache (demuxer-max-bytes)",
                            value = siftSettings.mpvDemuxerMaxBytesMb,
                            valueText = { mb -> "$mb MB" },
                            valueRange = 32..512,
                            step = 16,
                            isTablet = isTablet,
                            enabled = playbackEnabled,
                            onValueChange = SiftPreferencesRepository::setMpvDemuxerMaxBytesMb,
                        )
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsSliderRow(
                            title = "Max back cache (demuxer-max-back-bytes)",
                            value = siftSettings.mpvDemuxerMaxBackBytesMb,
                            valueText = { mb -> "$mb MB" },
                            valueRange = 16..256,
                            step = 16,
                            isTablet = isTablet,
                            enabled = playbackEnabled,
                            onValueChange = SiftPreferencesRepository::setMpvDemuxerMaxBackBytesMb,
                        )
                        SettingsGroupDivider(isTablet = isTablet)
                        SettingsSliderRow(
                            title = "Readahead duration (demuxer-readahead-secs)",
                            value = siftSettings.mpvReadaheadSecs,
                            valueText = { secs -> "${secs}s" },
                            valueRange = 10..300,
                            step = 10,
                            isTablet = isTablet,
                            enabled = playbackEnabled,
                            onValueChange = SiftPreferencesRepository::setMpvReadaheadSecs,
                        )
                    }
                }
            }
        } else {
        SettingsSection(
            title = stringResource(Res.string.settings_playback_page_buffer),
            isTablet = isTablet,
        ) {
            SettingsGroup(isTablet = isTablet) {
                val nativeMemorySupported = isExoNativeMemorySupported()
                val nativeMemoryInfo = if (nativeMemorySupported && settings.exoNativeMemoryEnabled) {
                    exoNativeMemoryInfo()
                } else {
                    null
                }
                SettingsSwitchRow(
                    title = stringResource(Res.string.settings_playback_exo_native_memory),
                    description = if (nativeMemorySupported) {
                        stringResource(Res.string.settings_playback_exo_native_memory_description)
                    } else {
                        stringResource(Res.string.settings_playback_exo_native_memory_unsupported)
                    },
                    checked = nativeMemorySupported && settings.exoNativeMemoryEnabled,
                    enabled = exoOptionsEnabled && nativeMemorySupported,
                    isTablet = isTablet,
                    onCheckedChange = PlayerSettingsRepository::setExoNativeMemoryEnabled,
                )
                if (nativeMemoryInfo != null) {
                    Text(
                        text = stringResource(
                            Res.string.settings_playback_exo_native_memory_device,
                            nativeMemoryInfo.ramLabel,
                            nativeMemoryInfo.safeLimitMb,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = if (isTablet) 20.dp else 16.dp, vertical = 4.dp),
                    )
                }
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = stringResource(Res.string.settings_playback_buffer_custom),
                    description = stringResource(Res.string.settings_playback_buffer_custom_description),
                    checked = settings.bufferEngineEnabled,
                    enabled = exoOptionsEnabled,
                    isTablet = isTablet,
                    onCheckedChange = PlayerSettingsRepository::setBufferEngineEnabled,
                )
                if (settings.bufferEngineEnabled) {
                    val nativeBuffers = nativeMemorySupported && settings.exoNativeMemoryEnabled
                    val maxDurationSec = if (nativeBuffers) {
                        BufferLimits.MAX_DURATION_SEC_NATIVE
                    } else {
                        BufferLimits.MAX_DURATION_SEC_HEAP
                    }
                    val durationStep = if (nativeBuffers) {
                        BufferLimits.DURATION_STEP_NATIVE_SEC
                    } else {
                        BufferLimits.DURATION_STEP_HEAP_SEC
                    }
                    val minSeconds = (settings.minBufferMs / 1_000)
                        .coerceIn(BufferLimits.MIN_DURATION_SEC, maxDurationSec)
                    val maxSeconds = (settings.maxBufferMs / 1_000)
                        .coerceIn(minSeconds, maxDurationSec)
                    Text(
                        text = stringResource(Res.string.settings_playback_buffer_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.padding(horizontal = if (isTablet) 20.dp else 16.dp, vertical = 8.dp),
                    )
                    SettingsSliderRow(
                        title = stringResource(Res.string.settings_playback_buffer_min),
                        value = minSeconds,
                        valueText = { seconds ->
                            stringResource(Res.string.settings_playback_buffer_seconds, seconds)
                        },
                        valueRange = BufferLimits.MIN_DURATION_SEC..maxDurationSec,
                        step = durationStep,
                        isTablet = isTablet,
                        enabled = exoOptionsEnabled,
                        onValueChange = { PlayerSettingsRepository.setMinBufferMs(it * 1_000) },
                    )
                    SettingsSliderRow(
                        title = stringResource(Res.string.settings_playback_buffer_max),
                        value = maxSeconds.coerceAtLeast(minSeconds),
                        valueText = { seconds ->
                            if (seconds <= minSeconds) {
                                stringResource(Res.string.settings_playback_buffer_same_as_min, minSeconds)
                            } else {
                                stringResource(Res.string.settings_playback_buffer_seconds, seconds)
                            }
                        },
                        valueRange = minSeconds.coerceAtLeast(BufferLimits.MIN_DURATION_SEC)..maxDurationSec,
                        step = durationStep,
                        isTablet = isTablet,
                        enabled = exoOptionsEnabled,
                        onValueChange = { PlayerSettingsRepository.setMaxBufferMs(maxOf(it, minSeconds) * 1_000) },
                    )
                    SettingsSliderRow(
                        title = stringResource(Res.string.settings_playback_buffer_initial),
                        value = settings.bufferForPlaybackMs / 1_000,
                        valueText = { seconds ->
                            stringResource(Res.string.settings_playback_buffer_seconds, seconds)
                        },
                        valueRange = BufferLimits.MIN_START_SEC..BufferLimits.MAX_START_SEC,
                        step = 1,
                        isTablet = isTablet,
                        enabled = exoOptionsEnabled,
                        onValueChange = { PlayerSettingsRepository.setBufferForPlaybackMs(it * 1_000) },
                    )
                    SettingsSliderRow(
                        title = stringResource(Res.string.settings_playback_buffer_rebuffer),
                        value = settings.bufferForPlaybackAfterRebufferMs / 1_000,
                        valueText = { seconds ->
                            stringResource(Res.string.settings_playback_buffer_seconds, seconds)
                        },
                        valueRange = BufferLimits.MIN_START_SEC..BufferLimits.MAX_REBUFFER_SEC,
                        step = 1,
                        isTablet = isTablet,
                        enabled = exoOptionsEnabled,
                        onValueChange = { PlayerSettingsRepository.setBufferForPlaybackAfterRebufferMs(it * 1_000) },
                    )
                    SettingsSliderRow(
                        title = stringResource(Res.string.settings_playback_buffer_back),
                        value = settings.backBufferDurationMs / 1_000,
                        valueText = { seconds ->
                            stringResource(Res.string.settings_playback_buffer_seconds, seconds)
                        },
                        valueRange = 0..BufferLimits.MAX_BACK_SEC,
                        step = BufferLimits.BACK_STEP_SEC,
                        isTablet = isTablet,
                        enabled = exoOptionsEnabled,
                        onValueChange = { PlayerSettingsRepository.setBackBufferDurationMs(it * 1_000) },
                    )
                    val memoryInfo = if (nativeBuffers) exoNativeMemoryInfo() else null
                    val safeTargetMb = if (nativeBuffers) {
                        memoryInfo?.safeLimitMb ?: BufferLimits.MIN_TARGET_MB
                    } else {
                        playbackHeapBufferMaxMb()
                    }
                    val maxTargetMb = if (nativeBuffers) {
                        memoryInfo?.warningLimitMb ?: safeTargetMb
                    } else {
                        safeTargetMb
                    }
                    val targetMb = settings.targetBufferSizeMb.coerceIn(
                        BufferLimits.MIN_TARGET_MB,
                        maxTargetMb,
                    )
                    SettingsSliderRow(
                        title = stringResource(Res.string.settings_playback_buffer_target),
                        value = targetMb,
                        valueText = { megabytes ->
                            stringResource(Res.string.settings_playback_vod_cache_size_value, megabytes)
                        },
                        valueRange = BufferLimits.MIN_TARGET_MB..maxTargetMb,
                        step = BufferLimits.TARGET_STEP_MB,
                        isTablet = isTablet,
                        enabled = exoOptionsEnabled && maxTargetMb > BufferLimits.MIN_TARGET_MB,
                        onValueChange = PlayerSettingsRepository::setTargetBufferSizeMb,
                    )
                    if (targetMb > safeTargetMb) {
                        Text(
                            text = stringResource(
                                Res.string.settings_playback_buffer_target_warning,
                                safeTargetMb,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = if (isTablet) 20.dp else 16.dp, vertical = 4.dp),
                        )
                    }
                }
                SettingsGroupDivider(isTablet = isTablet)
                SettingsSwitchRow(
                    title = stringResource(Res.string.settings_playback_vod_cache),
                    description = stringResource(Res.string.settings_playback_vod_cache_description),
                    checked = settings.vodCacheEnabled,
                    enabled = exoOptionsEnabled,
                    isTablet = isTablet,
                    onCheckedChange = PlayerSettingsRepository::setVodCacheEnabled,
                )
                if (settings.vodCacheEnabled) {
                    SettingsGroupDivider(isTablet = isTablet)
                    SettingsSwitchRow(
                        title = stringResource(Res.string.settings_playback_vod_cache_auto_size),
                        description = stringResource(Res.string.settings_playback_vod_cache_auto_size_description),
                        checked = settings.vodCacheSizeMode == VodCacheSizeMode.AUTO,
                        enabled = exoOptionsEnabled,
                        isTablet = isTablet,
                        onCheckedChange = { enabled ->
                            PlayerSettingsRepository.setVodCacheSizeMode(
                                if (enabled) VodCacheSizeMode.AUTO else VodCacheSizeMode.MANUAL,
                            )
                        },
                    )
                    if (settings.vodCacheSizeMode == VodCacheSizeMode.MANUAL) {
                        val freeBytes = playbackCacheUsableSpaceBytes()
                        val maxMb = VodCacheSizing.resolveManualMaxMb(freeBytes)
                        val sizeMb = settings.vodCacheSizeMb.coerceIn(
                            VodCacheSizing.MIN_SIZE_MB,
                            maxMb,
                        )
                        if (maxMb > VodCacheSizing.MIN_SIZE_MB) {
                            SettingsSliderRow(
                                title = stringResource(Res.string.settings_playback_vod_cache_size),
                                value = sizeMb,
                                valueText = { megabytes ->
                                    stringResource(Res.string.settings_playback_vod_cache_size_value, megabytes)
                                },
                                valueRange = VodCacheSizing.MIN_SIZE_MB..maxMb,
                                step = vodCacheSliderStep(VodCacheSizing.MIN_SIZE_MB, maxMb),
                                isTablet = isTablet,
                                enabled = exoOptionsEnabled,
                                onValueChange = PlayerSettingsRepository::setVodCacheSizeMb,
                            )
                        }
                    }
                    Text(
                        text = stringResource(Res.string.settings_playback_vod_cache_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.padding(horizontal = if (isTablet) 20.dp else 16.dp, vertical = 8.dp),
                    )
                }
            }
        }
        }

        SettingsSection(
            title = "Network & Parallel Downloads",
            isTablet = isTablet,
        ) {
            val parallelControlEnabled = if (isIos) playbackEnabled else exoOptionsEnabled
            SettingsGroup(isTablet = isTablet) {
                SettingsSwitchRow(
                    title = "Simultaneous chunk downloads",
                    description = if (isIos) {
                        "Downloads upcoming chunks in parallel over multiple HTTP connections via a local loopback proxy for libmpv. Automatically falls back for HLS/DASH or non-range servers."
                    } else {
                        "Downloads upcoming chunks in parallel over multiple HTTP connections in ExoPlayer. Automatically falls back for HLS/DASH or non-range servers."
                    },
                    checked = siftSettings.parallelConnectionsEnabled,
                    enabled = parallelControlEnabled,
                    isTablet = isTablet,
                    onCheckedChange = SiftPreferencesRepository::setParallelConnectionsEnabled,
                )
                if (siftSettings.parallelConnectionsEnabled) {
                    SettingsGroupDivider(isTablet = isTablet)
                    SettingsSliderRow(
                        title = "Parallel connections",
                        value = siftSettings.parallelConnectionCount,
                        valueText = { count -> "$count" },
                        valueRange = 2..12,
                        step = 1,
                        isTablet = isTablet,
                        enabled = parallelControlEnabled,
                        onValueChange = SiftPreferencesRepository::setParallelConnectionCount,
                    )
                    SettingsGroupDivider(isTablet = isTablet)
                    val chunkOptions = SiftPreferencesRepository.PARALLEL_CHUNK_SIZE_KB_OPTIONS
                    val chunkLabel = formatParallelChunkSize(siftSettings.parallelChunkSizeKb)
                    SettingsNavigationRow(
                        title = "Chunk size",
                        description = "Size of each parallel range request. Larger chunks improve high-bitrate 4K throughput; smaller chunks speed up seeking. Tap to cycle.",
                        enabled = parallelControlEnabled,
                        isTablet = isTablet,
                        trailingContent = { ValueBox(text = chunkLabel) },
                        onClick = {
                            val idx = chunkOptions.indexOf(siftSettings.parallelChunkSizeKb)
                            val next = chunkOptions[(idx + 1) % chunkOptions.size]
                            SiftPreferencesRepository.setParallelChunkSizeKb(next)
                        },
                    )
                }
                SettingsGroupDivider(isTablet = isTablet)
                SettingsNavigationRow(
                    title = "Reset buffer & network defaults",
                    description = "Restores default libmpv cache/readahead and parallel download settings.",
                    enabled = playbackEnabled,
                    isTablet = isTablet,
                    trailingContent = { ValueBox(text = "Reset") },
                    onClick = {
                        SiftPreferencesRepository.resetBufferAndNetworkDefaults()
                        NuvioToastController.show("Buffer & network defaults restored")
                    },
                )
            }
        }
    }
}

private fun formatParallelChunkSize(kb: Int): String =
    if (kb >= 1024) "${kb / 1024} MB" else "$kb KB"

private fun vodCacheSliderStep(minMb: Int, maxMb: Int): Int {
    val span = (maxMb - minMb).coerceAtLeast(1)
    val rough = span / 40
    return when {
        rough <= 50 -> 50
        rough <= 100 -> 100
        rough <= 250 -> 250
        rough <= 500 -> 500
        else -> 1024
    }
}
