package com.nuvio.app.features.sift

import com.nuvio.app.features.audiosync.SubtitleSyncStatus

internal actual fun siftSleepMs(ms: Long) {
    if (ms > 0L) runCatching { Thread.sleep(ms) }
}

internal actual fun isSiftSpeechModelReady(): Boolean = SubtitleSyncStatus.speechModel.value.downloaded
