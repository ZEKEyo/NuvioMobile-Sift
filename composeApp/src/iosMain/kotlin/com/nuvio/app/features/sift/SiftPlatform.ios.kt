package com.nuvio.app.features.sift

import com.nuvio.app.features.audiosync.IosAsrModel
import platform.Foundation.NSThread

internal actual fun siftSleepMs(ms: Long) {
    if (ms > 0L) NSThread.sleepForTimeInterval(ms.toDouble() / 1000.0)
}

internal actual fun isSiftSpeechModelReady(): Boolean = IosAsrModel.isReady()
