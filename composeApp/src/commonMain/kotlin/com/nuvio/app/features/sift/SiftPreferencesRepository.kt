package com.nuvio.app.features.sift

import com.nuvio.app.features.profiles.ProfileRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Snapshot of all Sift settings for reactive UI and engine configuration. */
data class SiftSettingsSnapshot(
    val removeProfanity: Boolean = false,
    val muteSwears: Boolean = true,
    val listenToAudio: Boolean = true,
    val listenToEverything: Boolean = false,
    val expectSwears: Boolean = true,
    val noisySceneWholeLine: Boolean = true,
    val headStart: Boolean = false,
    val dubtitles: Boolean = true,
    val dubtitleAutoSwitch: Boolean = true,
    val preferDubSources: Boolean = true,
    val lastUsed: Boolean = true,
) {
    fun applyTo(engine: SiftEngine, modelReady: Boolean) {
        val activeListen = removeProfanity && muteSwears && listenToAudio && modelReady
        engine.setOptions(
            matcher = SiftPreferencesRepository.matcher(),
            listening = activeListen,
            listenAll = activeListen && listenToEverything,
            padMs = 120L,
        )
        engine.setNoisySafe(noisySceneWholeLine)
    }
}

/**
 * Sift-owned preference state.
 *
 * Persistence is installed by the platform (NSUserDefaults on iOS, SharedPreferences on Android)
 * so Sift settings stay decoupled from upstream Nuvio's PlayerSettingsStorage schema.
 */
object SiftPreferencesRepository {
    const val REMOVE_PROFANITY_KEY = "sift_clean_swears"
    const val MUTE_SWEARS_KEY = "sift_mute_swears"
    const val LISTEN_TO_AUDIO_KEY = "sift_clean_swears_listen"
    const val LISTEN_TO_EVERYTHING_KEY = "sift_clean_swears_listen_all"
    const val EXPECT_SWEARS_KEY = "sift_expect_swears"
    const val NOISY_WHOLE_LINE_KEY = "sift_noisy_whole_line"
    const val HEAD_START_KEY = "sift_head_start"
    const val DUBTITLES_KEY = "sift_dubtitles"
    const val DUBTITLE_AUTO_SWITCH_KEY = "sift_dubtitle_auto_switch"
    const val PREFER_DUB_SOURCES_KEY = "sift_prefer_dub_sources"
    const val LAST_USED_KEY = "sift_last_used"

    private val _removeProfanity = MutableStateFlow(false)
    val removeProfanity: StateFlow<Boolean> = _removeProfanity.asStateFlow()

    // On by default: muting only happens while Remove Profanity is on.
    private val _muteSwears = MutableStateFlow(true)
    val muteSwears: StateFlow<Boolean> = _muteSwears.asStateFlow()

    private val _listenToAudio = MutableStateFlow(true)
    val listenToAudio: StateFlow<Boolean> = _listenToAudio.asStateFlow()

    private val _listenToEverything = MutableStateFlow(false)
    val listenToEverything: StateFlow<Boolean> = _listenToEverything.asStateFlow()

    private val _expectSwears = MutableStateFlow(true)
    val expectSwears: StateFlow<Boolean> = _expectSwears.asStateFlow()

    private val _noisySceneWholeLine = MutableStateFlow(true)
    val noisySceneWholeLine: StateFlow<Boolean> = _noisySceneWholeLine.asStateFlow()

    private val _headStart = MutableStateFlow(false)
    val headStart: StateFlow<Boolean> = _headStart.asStateFlow()

    private val _dubtitles = MutableStateFlow(true)
    val dubtitles: StateFlow<Boolean> = _dubtitles.asStateFlow()

    private val _dubtitleAutoSwitch = MutableStateFlow(true)
    val dubtitleAutoSwitch: StateFlow<Boolean> = _dubtitleAutoSwitch.asStateFlow()

    private val _preferDubSources = MutableStateFlow(true)
    val preferDubSources: StateFlow<Boolean> = _preferDubSources.asStateFlow()

    private val _lastUsed = MutableStateFlow(true)
    val lastUsed: StateFlow<Boolean> = _lastUsed.asStateFlow()

    private val _settings = MutableStateFlow(SiftSettingsSnapshot())
    val settings: StateFlow<SiftSettingsSnapshot> = _settings.asStateFlow()

    private var loadedProfileId: Int? = null
    private var load: ((key: String) -> Boolean?)? = null
    private var save: ((key: String, value: Boolean) -> Unit)? = null
    private var loadString: ((key: String) -> String?)? = null
    private var saveString: ((key: String, value: String) -> Unit)? = null

    fun installPersistence(
        load: (key: String) -> Boolean?,
        save: (key: String, value: Boolean) -> Unit,
        loadString: ((key: String) -> String?)? = null,
        saveString: ((key: String, value: String) -> Unit)? = null,
    ) {
        this.load = load
        this.save = save
        this.loadString = loadString
        this.saveString = saveString
        loadedProfileId = null
    }

    fun readString(key: String): String? = loadString?.invoke(key)

    fun writeString(key: String, value: String) {
        saveString?.invoke(key, value)
    }

    fun ensureLoaded() {
        val profileId = ProfileRepository.activeProfileId
        if (loadedProfileId == profileId) return
        _removeProfanity.value = load?.invoke(REMOVE_PROFANITY_KEY) ?: false
        _muteSwears.value = load?.invoke(MUTE_SWEARS_KEY) ?: true
        _listenToAudio.value = load?.invoke(LISTEN_TO_AUDIO_KEY) ?: true
        _listenToEverything.value = load?.invoke(LISTEN_TO_EVERYTHING_KEY) ?: false
        _expectSwears.value = load?.invoke(EXPECT_SWEARS_KEY) ?: true
        _noisySceneWholeLine.value = load?.invoke(NOISY_WHOLE_LINE_KEY) ?: true
        _headStart.value = load?.invoke(HEAD_START_KEY) ?: false
        _dubtitles.value = load?.invoke(DUBTITLES_KEY) ?: true
        _dubtitleAutoSwitch.value = load?.invoke(DUBTITLE_AUTO_SWITCH_KEY) ?: true
        _preferDubSources.value = load?.invoke(PREFER_DUB_SOURCES_KEY) ?: true
        _lastUsed.value = load?.invoke(LAST_USED_KEY) ?: true
        loadedProfileId = profileId
        publishSnapshot()
    }

    fun setRemoveProfanity(enabled: Boolean) = update(_removeProfanity, REMOVE_PROFANITY_KEY, enabled)
    fun setMuteSwears(enabled: Boolean) = update(_muteSwears, MUTE_SWEARS_KEY, enabled)
    fun setListenToAudio(enabled: Boolean) = update(_listenToAudio, LISTEN_TO_AUDIO_KEY, enabled)
    fun setListenToEverything(enabled: Boolean) = update(_listenToEverything, LISTEN_TO_EVERYTHING_KEY, enabled)
    fun setExpectSwears(enabled: Boolean) = update(_expectSwears, EXPECT_SWEARS_KEY, enabled)
    fun setNoisySceneWholeLine(enabled: Boolean) = update(_noisySceneWholeLine, NOISY_WHOLE_LINE_KEY, enabled)
    fun setHeadStart(enabled: Boolean) = update(_headStart, HEAD_START_KEY, enabled)
    fun setDubtitles(enabled: Boolean) = update(_dubtitles, DUBTITLES_KEY, enabled)
    fun setDubtitleAutoSwitch(enabled: Boolean) = update(_dubtitleAutoSwitch, DUBTITLE_AUTO_SWITCH_KEY, enabled)
    fun setPreferDubSources(enabled: Boolean) = update(_preferDubSources, PREFER_DUB_SOURCES_KEY, enabled)
    fun setLastUsed(enabled: Boolean) = update(_lastUsed, LAST_USED_KEY, enabled)

    fun applyRecommendedSettings() {
        setRemoveProfanity(true)
        setMuteSwears(true)
        setListenToAudio(true)
        setListenToEverything(false)
        setExpectSwears(true)
        setNoisySceneWholeLine(true)
        setHeadStart(false)
        setDubtitles(true)
        setDubtitleAutoSwitch(true)
        setPreferDubSources(true)
        setLastUsed(true)
    }

    private fun update(state: MutableStateFlow<Boolean>, key: String, enabled: Boolean) {
        ensureLoaded()
        if (state.value == enabled) return
        state.value = enabled
        save?.invoke(key, enabled)
        publishSnapshot()
    }

    private fun publishSnapshot() {
        _settings.value = SiftSettingsSnapshot(
            removeProfanity = _removeProfanity.value,
            muteSwears = _muteSwears.value,
            listenToAudio = _listenToAudio.value,
            listenToEverything = _listenToEverything.value,
            expectSwears = _expectSwears.value,
            noisySceneWholeLine = _noisySceneWholeLine.value,
            headStart = _headStart.value,
            dubtitles = _dubtitles.value,
            dubtitleAutoSwitch = _dubtitleAutoSwitch.value,
            preferDubSources = _preferDubSources.value,
            lastUsed = _lastUsed.value,
        )
    }

    fun matcher(): ProfanityMatcher = ProfanityMatcher.standard()
}
