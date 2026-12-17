package com.nuvio.app.features.sift

import com.nuvio.app.features.sift.dubtitle.DubtitleMemory
import com.nuvio.app.features.sift.dubtitle.SiftShowKnowledge

internal expect fun siftSleepMs(ms: Long)

internal expect fun isSiftSpeechModelReady(): Boolean

internal data class SiftDiskUsage(
    val parakeetBytes: Long = 0L,
    val compactBytes: Long = 0L,
    val tempSubtitleFiles: Int = 0,
    val tempSubtitleBytes: Long = 0L,
)

internal expect fun readSiftDiskUsage(): SiftDiskUsage

internal expect fun clearSiftTempSubtitles(): Int

internal expect fun siftAiProofreaderStatus(): String

internal expect fun runSiftAiProofread(instructions: String, prompt: String): String?

internal expect fun siftFormatLocalClock(epochMs: Long): String

internal expect fun siftGrabSeekThumbnailJpeg(
    url: String,
    headers: Map<String, String>,
    positionMs: Long,
): ByteArray?

/** Formats a live finish time ("Ends 9:42 PM") from remaining duration & playback speed. */
internal fun siftFormatEndsAt(
    positionMs: Long,
    durationMs: Long,
    playbackSpeed: Float,
    nowEpochMs: Long,
): String? {
    if (durationMs <= 0L) return null
    val speed = if (playbackSpeed > 0.1f && playbackSpeed <= 8f) playbackSpeed else 1f
    val remainingMs = ((durationMs - positionMs).coerceAtLeast(0L) / speed).toLong()
    val clock = siftFormatLocalClock(nowEpochMs + remainingMs).trim()
    return if (clock.isNotEmpty()) "Ends $clock" else null
}

data class SiftStorageSnapshot(
    val parakeetBytes: Long = 0L,
    val compactBytes: Long = 0L,
    val tempSubtitleFiles: Int = 0,
    val tempSubtitleBytes: Long = 0L,
    val knowledgeShows: Int = 0,
    val knowledgeTerms: Int = 0,
    val knowledgeBytes: Long = 0L,
    val memoryEpisodes: Int = 0,
    val memoryBytes: Long = 0L,
    val lastUsedEntries: Int = 0,
    val lastUsedBytes: Long = 0L,
) {
    val totalCacheBytes: Long
        get() = tempSubtitleBytes + knowledgeBytes + memoryBytes + lastUsedBytes

    val totalBytes: Long
        get() = parakeetBytes + compactBytes + totalCacheBytes
}

internal fun readSiftStorageSnapshot(): SiftStorageSnapshot {
    val disk = runCatching { readSiftDiskUsage() }.getOrDefault(SiftDiskUsage())
    val (kShows, kTerms, kBytes) = runCatching { SiftShowKnowledge.storageStats() }.getOrDefault(Triple(0, 0, 0L))
    val (mEpisodes, mBytes) = runCatching { DubtitleMemory.storageStats() }.getOrDefault(0 to 0L)
    val (lEntries, lBytes) = runCatching { SiftLastUsed.storageStats() }.getOrDefault(0 to 0L)
    return SiftStorageSnapshot(
        parakeetBytes = disk.parakeetBytes,
        compactBytes = disk.compactBytes,
        tempSubtitleFiles = disk.tempSubtitleFiles,
        tempSubtitleBytes = disk.tempSubtitleBytes,
        knowledgeShows = kShows,
        knowledgeTerms = kTerms,
        knowledgeBytes = kBytes,
        memoryEpisodes = mEpisodes,
        memoryBytes = mBytes,
        lastUsedEntries = lEntries,
        lastUsedBytes = lBytes,
    )
}

internal fun clearAllSiftCacheKeepingModels() {
    runCatching { clearSiftTempSubtitles() }
    runCatching { SiftShowKnowledge.clearAll() }
    runCatching { DubtitleMemory.clearAll() }
    runCatching { SiftLastUsed.clearAll() }
    SiftDiagnostics.record("Storage", "cleared all Sift cache (kept speech models)")
}

internal fun formatSiftBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    if (kb < 1.0) return "$bytes B"
    val mb = kb / 1024.0
    if (mb < 1.0) return "${kb.toInt()} KB"
    val tenths = ((mb * 10.0) + 0.5).toLong()
    return if (tenths >= 100L) "${tenths / 10} MB" else "${tenths / 10}.${tenths % 10} MB"
}
