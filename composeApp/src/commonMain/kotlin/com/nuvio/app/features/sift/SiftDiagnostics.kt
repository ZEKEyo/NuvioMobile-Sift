package com.nuvio.app.features.sift

import com.nuvio.app.core.build.AppVersionConfig
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Lightweight in-memory ring buffer of recent Nuvio Sift events (dubtitle scoring, audio track
 * selection, speech listening, swear detections, and mute ranges). Lets the user copy a concise
 * diagnostic summary straight from Settings without needing Xcode or a Mac.
 */
object SiftDiagnostics {
    private const val MAX_LINES = 180

    private val lock = SynchronizedObject()
    private val lines = ArrayDeque<String>(MAX_LINES)
    private var seq = 0L

    fun record(tag: String, message: String) {
        synchronized(lock) {
            if (lines.size >= MAX_LINES) lines.removeFirst()
            lines.addLast("#${++seq} [$tag] $message")
        }
    }

    fun clear() {
        synchronized(lock) {
            lines.clear()
        }
    }

    fun dump(): String = synchronized(lock) {
        val settings = SiftPreferencesRepository.settings.value
        val dub = com.nuvio.app.features.sift.dubtitle.DubtitleStatus
        buildString {
            appendLine("=== Nuvio Sift Diagnostics ===")
            appendLine(
                "version: Sift build ${AppVersionConfig.SIFT_BUILD} (${AppVersionConfig.SIFT_COMMIT.take(7)}) " +
                    "/ Nuvio ${AppVersionConfig.VERSION_NAME} (${AppVersionConfig.VERSION_CODE})",
            )
            appendLine(
                "settings: profanity=${settings.removeProfanity}, mute=${settings.muteSwears}, " +
                    "listen=${settings.listenToAudio}, listenAll=${settings.listenToEverything}, " +
                    "noisySafe=${settings.noisySceneWholeLine}, headStart=${settings.headStart}, " +
                    "animeProfanityOff=${settings.disableProfanityForAnime}, " +
                    "dubtitles=${settings.dubtitles}, dubAnimeOnly=${settings.dubtitlesAnimeOnly}, " +
                    "autoSwitch=${settings.dubtitleAutoSwitch}, preferDub=${settings.preferDubSources}, " +
                    "lastUsed=${settings.lastUsed}, subsPerAddon=${settings.subtitlesPerAddon}, " +
                    "showIncorrectSubs=${settings.showPresumedIncorrectSubtitles}, " +
                    "mpvCache=${settings.mpvCacheEnabled}(${settings.mpvDemuxerMaxBytesMb}M/${settings.mpvDemuxerMaxBackBytesMb}M/${settings.mpvReadaheadSecs}s), " +
                    "parallel=${settings.parallelConnectionsEnabled}(${settings.parallelConnectionCount}x${settings.parallelChunkSizeKb}KB)",
            )
            val model = com.nuvio.app.features.audiosync.SubtitleSyncStatus.speechModel.value
            val cov = dub.coverage.value
            val covText = cov?.let {
                "${it.checked}/${it.totalEnglish} (all=${it.totalAll}, dups=${it.duplicates}, fail=${it.failed}, done=${it.done})"
            } ?: "-"
            val storage = runCatching { readSiftStorageSnapshot() }.getOrNull()
            appendLine(
                "session: isAnime=${dub.isAnimeContent}, type=${dub.contentType ?: "-"}, " +
                    "title=${dub.showTitle ?: "-"}, S${dub.season ?: "-"}E${dub.episode ?: "-"}, " +
                    "scores=${dub.scores.value.size}, coverage=$covText, " +
                    "speechModelReady=${isSiftSpeechModelReady()}, activeModel=${model.activeModelName}, " +
                    "autoDubActive=${com.nuvio.app.features.sift.dubtitle.AutoDubtitle.active}, " +
                    "autoDubRef=${com.nuvio.app.features.sift.dubtitle.AutoDubtitle.hasReference()}, " +
                    "autoDubCues=${com.nuvio.app.features.sift.dubtitle.AutoDubtitle.recordedCueCount()}, " +
                    "aiProofreader=${com.nuvio.app.features.sift.dubtitle.SiftAiProofreader.statusSummary()}",
            )
            if (storage != null) {
                appendLine(
                    "storage: total=${formatSiftBytes(storage.totalBytes)}, " +
                        "pro=${formatSiftBytes(storage.parakeetBytes)}, compact=${formatSiftBytes(storage.compactBytes)}, " +
                        "tempSubs=${storage.tempSubtitleFiles}(${formatSiftBytes(storage.tempSubtitleBytes)}), " +
                        "knowledge=${storage.knowledgeShows}shows/${storage.knowledgeTerms}terms, " +
                        "memory=${storage.memoryEpisodes}eps, lastUsed=${storage.lastUsedEntries}",
                )
            }
            appendLine("events (${lines.size}):")
            if (lines.isEmpty()) {
                appendLine("  (no playback events recorded yet)")
            } else {
                for (line in lines) appendLine("  $line")
            }
        }
    }
}
