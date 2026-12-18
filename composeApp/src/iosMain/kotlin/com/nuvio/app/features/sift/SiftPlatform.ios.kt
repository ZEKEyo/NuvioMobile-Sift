package com.nuvio.app.features.sift

import com.nuvio.app.features.audiosync.AudioSyncNativeRegistry
import com.nuvio.app.features.audiosync.IosAsrModel
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSThread
import platform.Foundation.NSUserDomainMask
import platform.posix.memcpy

internal actual fun siftSleepMs(ms: Long) {
    if (ms > 0L) NSThread.sleepForTimeInterval(ms.toDouble() / 1000.0)
}

internal actual fun isSiftSpeechModelReady(): Boolean = IosAsrModel.isReady()

private fun iosTempSubtitlesDirectory(): String? {
    val caches = NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true)
        .firstOrNull() as? String ?: return null
    return "$caches/subtitles"
}

@OptIn(ExperimentalForeignApi::class)
internal actual fun readSiftDiskUsage(): SiftDiskUsage {
    val (pro, compact, _) = IosAsrModel.diskUsageBytes()
    var subFiles = 0
    var subBytes = 0L
    val dir = iosTempSubtitlesDirectory()
    if (dir != null) {
        val fm = NSFileManager.defaultManager
        val items = fm.contentsOfDirectoryAtPath(dir, null)
        if (items != null) {
            for (item in items) {
                val name = item as? String ?: continue
                val attrs = fm.attributesOfItemAtPath("$dir/$name", null) ?: continue
                val size = (attrs[NSFileSize] as? NSNumber)?.longLongValue ?: 0L
                subFiles++
                subBytes += size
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

@OptIn(ExperimentalForeignApi::class)
internal actual fun clearSiftTempSubtitles(): Int {
    val dir = iosTempSubtitlesDirectory() ?: return 0
    val fm = NSFileManager.defaultManager
    val items = fm.contentsOfDirectoryAtPath(dir, null) ?: return 0
    var removed = 0
    for (item in items) {
        val name = item as? String ?: continue
        if (fm.removeItemAtPath("$dir/$name", null)) removed++
    }
    return removed
}

internal actual fun siftAiProofreaderStatus(): String =
    AudioSyncNativeRegistry.bridge?.aiProofreaderStatus() ?: "unavailable"

internal actual fun runSiftAiProofread(instructions: String, prompt: String): String? =
    AudioSyncNativeRegistry.bridge?.proofreadDubtitle(instructions, prompt)

internal actual fun siftFormatLocalClock(epochMs: Long): String = runCatching {
    val formatter = platform.Foundation.NSDateFormatter().apply {
        dateStyle = platform.Foundation.NSDateFormatterNoStyle
        timeStyle = platform.Foundation.NSDateFormatterShortStyle
    }
    val date = platform.Foundation.NSDate(timeIntervalSinceReferenceDate = (epochMs / 1000.0) - 978307200.0)
    formatter.stringFromDate(date)
}.getOrDefault("")

@OptIn(ExperimentalForeignApi::class)
internal actual fun siftGrabSeekThumbnailJpeg(
    url: String,
    headers: Map<String, String>,
    positionMs: Long,
): ByteArray? {
    val data = AudioSyncNativeRegistry.bridge?.grabSeekThumbnail(url, headers, positionMs) ?: return null
    val len = data.length.toInt()
    val src = data.bytes ?: return null
    if (len <= 0) return null
    val bytes = ByteArray(len)
    bytes.usePinned { pinned ->
        memcpy(pinned.addressOf(0), src, len.convert())
    }
    return bytes
}
