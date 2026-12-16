package com.nuvio.app.features.audiosync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** State of the on-device speech recognition model used by Sift and audio subtitle sync. */
data class SpeechModelState(
    val supported: Boolean = false,
    val sizeMb: Int = 0,
    val downloaded: Boolean = false,
    val downloading: Boolean = false,
    /** 0..1 while downloading. */
    val progress: Float = 0f,
    val error: String? = null,
    val proDownloaded: Boolean = false,
    val compactDownloaded: Boolean = false,
    val proSizeMb: Int = 631,
    val compactSizeMb: Int = 74,
    val activeModelName: String = "None",
    /** `"pro"` or `"compact"` while downloading, null when idle. */
    val downloadingTier: String? = null,
)

/** Download state and actions for the optional on-device English speech model. */
internal object SubtitleSyncStatus {
    private val speechModelState = MutableStateFlow(SpeechModelState())
    val speechModel: StateFlow<SpeechModelState> = speechModelState.asStateFlow()
    var modelActions: SpeechModelActions? = null

    fun publishSpeechModel(state: SpeechModelState) {
        speechModelState.value = state
    }
}

internal interface SpeechModelActions {
    fun download()
    fun delete()
    fun downloadPro() = download()
    fun deletePro() = delete()
    fun downloadCompact() = download()
    fun deleteCompact() = delete()
}
