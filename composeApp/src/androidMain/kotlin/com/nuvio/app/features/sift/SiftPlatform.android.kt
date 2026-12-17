package com.nuvio.app.features.sift

import com.nuvio.app.features.audiosync.SubtitleSyncStatus
import com.nuvio.app.features.audiosync.asr.AsrModel
import java.io.File

internal actual fun siftSleepMs(ms: Long) {
    if (ms > 0L) runCatching { Thread.sleep(ms) }
}

internal actual fun isSiftSpeechModelReady(): Boolean = SubtitleSyncStatus.speechModel.value.downloaded

internal actual fun readSiftDiskUsage(): SiftDiskUsage {
    val (pro, compact, _) = AsrModel.diskUsageBytes()
    val ctx = AsrModel.appContextOrNull()
    var subFiles = 0
    var subBytes = 0L
    if (ctx != null) {
        val dir = File(ctx.cacheDir, "subtitles")
        if (dir.exists()) {
            dir.listFiles()?.filter { it.isFile }?.forEach {
                subFiles++
                subBytes += it.length()
            }
        }
    }
    return SiftDiskUsage(
        parakeetBytes = pro,
        compactBytes = compact,
        tempSubtitleFiles = subFiles,
        tempSubtitleBytes = subBytes,
    )
}

internal actual fun clearSiftTempSubtitles(): Int {
    val ctx = AsrModel.appContextOrNull() ?: return 0
    val dir = File(ctx.cacheDir, "subtitles")
    if (!dir.exists()) return 0
    var removed = 0
    dir.listFiles()?.filter { it.isFile }?.forEach {
        if (it.delete()) removed++
    }
    return removed
}

internal actual fun siftAiProofreaderStatus(): String = "unsupported"

internal actual fun runSiftAiProofread(instructions: String, prompt: String): String? = null
