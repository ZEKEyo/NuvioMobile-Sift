package com.nuvio.app.features.sift.dubtitle

import com.nuvio.app.core.network.createApiHttpClient
import com.nuvio.app.features.sift.SiftDiagnostics
import com.nuvio.app.features.sift.SiftPreferencesRepository
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Uploads completed/in-progress AI-generated dubtitle `.srt` transcripts to the shared
 * Sift Dubtitle Cache (`https://sift-nuvio.vercel.app/dubtitle`) so once an episode is
 * transcribed on any device, future watches on iPhone & Android TV receive it instantly.
 */
internal object SiftDubtitleCacheUploader {
    private const val ENDPOINT = "https://sift-nuvio.vercel.app/dubtitle"
    private const val MIN_CUES_TO_UPLOAD = 25
    private const val STEP_CUES_BETWEEN_UPLOADS = 35

    private val lock = SynchronizedObject()
    private val lastUploadedCues = HashMap<String, Int>()
    private val json = Json { encodeDefaults = true }
    private val http by lazy { createApiHttpClient() }
    private val uploadScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Serializable
    private data class UploadPayload(
        val contentKey: String,
        val altKeys: List<String> = emptyList(),
        val srt: String,
        val cueCount: Int,
        val wordCount: Int = 0,
        val durationMs: Long = 0L,
    )

    fun maybeUpload(
        scope: CoroutineScope,
        contentKey: String?,
        altKeys: List<String> = emptyList(),
        durationMs: Long = 0L,
        forceFinal: Boolean = false,
    ) {
        if (!SiftPreferencesRepository.settings.value.shareAiDubtitles) return
        val key = contentKey?.trim()?.takeIf { it.isNotBlank() } ?: return
        val currentCount = AutoDubtitle.recordedCueCount()
        if (currentCount < MIN_CUES_TO_UPLOAD) return

        val prevCount = synchronized(lock) {
            if (lastUploadedCues.size > 64) lastUploadedCues.clear()
            val prev = lastUploadedCues[key] ?: 0
            val ok = if (forceFinal) currentCount > prev else currentCount >= prev + STEP_CUES_BETWEEN_UPLOADS || prev == 0
            if (ok) {
                lastUploadedCues[key] = currentCount
                prev
            } else {
                -1
            }
        }
        if (prevCount < 0) return

        val (srt, count) = AutoDubtitle.exportSrt()
        if (srt.isBlank() || count < MIN_CUES_TO_UPLOAD) {
            synchronized(lock) { lastUploadedCues[key] = prevCount }
            return
        }

        val payload = UploadPayload(
            contentKey = key,
            altKeys = altKeys.filter { it.isNotBlank() && it != key }.distinct(),
            srt = srt,
            cueCount = count,
            durationMs = durationMs,
        )
        val targetScope = if (forceFinal) uploadScope else scope
        targetScope.launch(Dispatchers.Default) {
            runCatching {
                val resp = http.post(ENDPOINT) {
                    contentType(ContentType.Application.Json)
                    setBody(json.encodeToString(payload))
                }
                if (resp.status.value !in 200..299) {
                    synchronized(lock) {
                        if (lastUploadedCues[key] == currentCount) lastUploadedCues[key] = prevCount
                    }
                }
                SiftDiagnostics.record("DubtitleCache", "uploaded $count cues for $key (HTTP ${resp.status.value})")
            }.onFailure { err ->
                synchronized(lock) {
                    if (lastUploadedCues[key] == currentCount) lastUploadedCues[key] = prevCount
                }
                SiftDiagnostics.record("DubtitleCache", "upload skipped (${err.message ?: "network error"})")
            }
        }
    }
}
