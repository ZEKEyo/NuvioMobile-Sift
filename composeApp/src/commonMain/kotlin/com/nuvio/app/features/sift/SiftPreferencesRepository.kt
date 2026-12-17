package com.nuvio.app.features.sift

import com.nuvio.app.features.profiles.ProfileRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Snapshot of all Sift settings for reactive UI and engine configuration. */
data class SiftSettingsSnapshot(
    val removeProfanity: Boolean = true,
    val muteSwears: Boolean = true,
    val listenToAudio: Boolean = true,
    val listenToEverything: Boolean = true,
    val expectSwears: Boolean = true,
    val noisySceneWholeLine: Boolean = false,
    val headStart: Boolean = true,
    val disableProfanityForAnime: Boolean = true,
    val dubtitles: Boolean = true,
    val dubtitlesAnimeOnly: Boolean = true,
    val dubtitleAutoSwitch: Boolean = true,
    val shareAiDubtitles: Boolean = true,
    val aiProofreader: Boolean = true,
    val preferDubSources: Boolean = true,
    val lastUsed: Boolean = true,
    val subtitlesPerAddon: Int = 0,
    val showPresumedIncorrectSubtitles: Boolean = false,
    val parallelConnectionsEnabled: Boolean = true,
    val parallelConnectionCount: Int = 4,
    val parallelChunkSizeKb: Int = 16384,
    val mpvCacheEnabled: Boolean = true,
    val mpvDemuxerMaxBytesMb: Int = 160,
    val mpvDemuxerMaxBackBytesMb: Int = 80,
    val mpvReadaheadSecs: Int = 80,
) {
    /** True when profanity censoring should be active for the current item. */
    fun effectiveRemoveProfanity(isAnime: Boolean): Boolean =
        removeProfanity && !(disableProfanityForAnime && isAnime)

    /** True when profanity muting should be active for the current item. */
    fun effectiveMuteProfanity(isAnime: Boolean): Boolean =
        effectiveRemoveProfanity(isAnime) && muteSwears

    /** True when Dubtitle matching should run for the current item. */
    fun effectiveDubtitles(isAnime: Boolean): Boolean =
        dubtitles && (!dubtitlesAnimeOnly || isAnime)

    fun applyTo(engine: SiftEngine, modelReady: Boolean, isAnime: Boolean = false) {
        val activeListen = effectiveMuteProfanity(isAnime) && listenToAudio && modelReady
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
    const val DISABLE_PROFANITY_FOR_ANIME_KEY = "sift_disable_profanity_anime"
    const val DUBTITLES_KEY = "sift_dubtitles"
    const val DUBTITLES_ANIME_ONLY_KEY = "sift_dubtitles_anime_only"
    const val DUBTITLE_AUTO_SWITCH_KEY = "sift_dubtitle_auto_switch"
    const val SHARE_AI_DUBTITLES_KEY = "sift_share_ai_dubtitles"
    const val AI_PROOFREADER_KEY = "sift_ai_proofreader"
    const val PREFER_DUB_SOURCES_KEY = "sift_prefer_dub_sources"
    const val LAST_USED_KEY = "sift_last_used"
    const val SUBTITLES_PER_ADDON_KEY = "sift_subtitles_per_addon"
    const val SHOW_PRESUMED_INCORRECT_SUBS_KEY = "sift_show_presumed_incorrect_subs"
    const val PARALLEL_CONNECTIONS_ENABLED_KEY = "sift_parallel_connections_enabled"
    const val PARALLEL_CONNECTION_COUNT_KEY = "sift_parallel_connection_count"
    const val PARALLEL_CHUNK_SIZE_KB_KEY = "sift_parallel_chunk_size_kb"
    const val MPV_CACHE_ENABLED_KEY = "sift_mpv_cache_enabled"
    const val MPV_DEMUXER_MAX_BYTES_MB_KEY = "sift_mpv_demuxer_max_bytes_mb"
    const val MPV_DEMUXER_MAX_BACK_BYTES_MB_KEY = "sift_mpv_demuxer_max_back_bytes_mb"
    const val MPV_READAHEAD_SECS_KEY = "sift_mpv_readahead_secs"

    val SUBTITLES_PER_ADDON_OPTIONS = listOf(1, 2, 3, 5, 10, 0)
    val PARALLEL_CHUNK_SIZE_KB_OPTIONS = listOf(512, 1024, 2048, 4096, 8192, 16384)

    private val _removeProfanity = MutableStateFlow(true)
    val removeProfanity: StateFlow<Boolean> = _removeProfanity.asStateFlow()

    // On by default: muting only happens while Remove Profanity is on.
    private val _muteSwears = MutableStateFlow(true)
    val muteSwears: StateFlow<Boolean> = _muteSwears.asStateFlow()

    private val _listenToAudio = MutableStateFlow(true)
    val listenToAudio: StateFlow<Boolean> = _listenToAudio.asStateFlow()

    private val _listenToEverything = MutableStateFlow(true)
    val listenToEverything: StateFlow<Boolean> = _listenToEverything.asStateFlow()

    private val _expectSwears = MutableStateFlow(true)
    val expectSwears: StateFlow<Boolean> = _expectSwears.asStateFlow()

    private val _noisySceneWholeLine = MutableStateFlow(false)
    val noisySceneWholeLine: StateFlow<Boolean> = _noisySceneWholeLine.asStateFlow()

    private val _headStart = MutableStateFlow(true)
    val headStart: StateFlow<Boolean> = _headStart.asStateFlow()

    private val _disableProfanityForAnime = MutableStateFlow(true)
    val disableProfanityForAnime: StateFlow<Boolean> = _disableProfanityForAnime.asStateFlow()

    private val _dubtitles = MutableStateFlow(true)
    val dubtitles: StateFlow<Boolean> = _dubtitles.asStateFlow()

    private val _dubtitlesAnimeOnly = MutableStateFlow(true)
    val dubtitlesAnimeOnly: StateFlow<Boolean> = _dubtitlesAnimeOnly.asStateFlow()

    private val _dubtitleAutoSwitch = MutableStateFlow(true)
    val dubtitleAutoSwitch: StateFlow<Boolean> = _dubtitleAutoSwitch.asStateFlow()

    private val _shareAiDubtitles = MutableStateFlow(true)
    val shareAiDubtitles: StateFlow<Boolean> = _shareAiDubtitles.asStateFlow()

    private val _aiProofreader = MutableStateFlow(true)
    val aiProofreader: StateFlow<Boolean> = _aiProofreader.asStateFlow()

    private val _preferDubSources = MutableStateFlow(true)
    val preferDubSources: StateFlow<Boolean> = _preferDubSources.asStateFlow()

    private val _lastUsed = MutableStateFlow(true)
    val lastUsed: StateFlow<Boolean> = _lastUsed.asStateFlow()

    private val _subtitlesPerAddon = MutableStateFlow(0)
    val subtitlesPerAddon: StateFlow<Int> = _subtitlesPerAddon.asStateFlow()

    private val _showPresumedIncorrectSubtitles = MutableStateFlow(false)
    val showPresumedIncorrectSubtitles: StateFlow<Boolean> = _showPresumedIncorrectSubtitles.asStateFlow()

    private val _parallelConnectionsEnabled = MutableStateFlow(true)
    val parallelConnectionsEnabled: StateFlow<Boolean> = _parallelConnectionsEnabled.asStateFlow()

    private val _parallelConnectionCount = MutableStateFlow(4)
    val parallelConnectionCount: StateFlow<Int> = _parallelConnectionCount.asStateFlow()

    private val _parallelChunkSizeKb = MutableStateFlow(16384)
    val parallelChunkSizeKb: StateFlow<Int> = _parallelChunkSizeKb.asStateFlow()

    private val _mpvCacheEnabled = MutableStateFlow(true)
    val mpvCacheEnabled: StateFlow<Boolean> = _mpvCacheEnabled.asStateFlow()

    private val _mpvDemuxerMaxBytesMb = MutableStateFlow(160)
    val mpvDemuxerMaxBytesMb: StateFlow<Int> = _mpvDemuxerMaxBytesMb.asStateFlow()

    private val _mpvDemuxerMaxBackBytesMb = MutableStateFlow(80)
    val mpvDemuxerMaxBackBytesMb: StateFlow<Int> = _mpvDemuxerMaxBackBytesMb.asStateFlow()

    private val _mpvReadaheadSecs = MutableStateFlow(80)
    val mpvReadaheadSecs: StateFlow<Int> = _mpvReadaheadSecs.asStateFlow()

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
        _removeProfanity.value = load?.invoke(REMOVE_PROFANITY_KEY) ?: true
        _muteSwears.value = load?.invoke(MUTE_SWEARS_KEY) ?: true
        _listenToAudio.value = load?.invoke(LISTEN_TO_AUDIO_KEY) ?: true
        _listenToEverything.value = load?.invoke(LISTEN_TO_EVERYTHING_KEY) ?: true
        _expectSwears.value = load?.invoke(EXPECT_SWEARS_KEY) ?: true
        _noisySceneWholeLine.value = load?.invoke(NOISY_WHOLE_LINE_KEY) ?: false
        _headStart.value = load?.invoke(HEAD_START_KEY) ?: true
        _disableProfanityForAnime.value = load?.invoke(DISABLE_PROFANITY_FOR_ANIME_KEY) ?: true
        _dubtitles.value = load?.invoke(DUBTITLES_KEY) ?: true
        _dubtitlesAnimeOnly.value = load?.invoke(DUBTITLES_ANIME_ONLY_KEY) ?: true
        _dubtitleAutoSwitch.value = load?.invoke(DUBTITLE_AUTO_SWITCH_KEY) ?: true
        _shareAiDubtitles.value = load?.invoke(SHARE_AI_DUBTITLES_KEY) ?: true
        _aiProofreader.value = load?.invoke(AI_PROOFREADER_KEY) ?: true
        _preferDubSources.value = load?.invoke(PREFER_DUB_SOURCES_KEY) ?: true
        _lastUsed.value = load?.invoke(LAST_USED_KEY) ?: true
        _subtitlesPerAddon.value = loadString?.invoke(SUBTITLES_PER_ADDON_KEY)?.toIntOrNull()?.coerceIn(0, 50) ?: 0
        _showPresumedIncorrectSubtitles.value = load?.invoke(SHOW_PRESUMED_INCORRECT_SUBS_KEY) ?: false
        _parallelConnectionsEnabled.value = load?.invoke(PARALLEL_CONNECTIONS_ENABLED_KEY) ?: true
        _parallelConnectionCount.value = loadString?.invoke(PARALLEL_CONNECTION_COUNT_KEY)?.toIntOrNull()?.coerceIn(2, 12) ?: 4
        _parallelChunkSizeKb.value = loadString?.invoke(PARALLEL_CHUNK_SIZE_KB_KEY)?.toIntOrNull()?.coerceIn(512, 16384) ?: 16384
        _mpvCacheEnabled.value = load?.invoke(MPV_CACHE_ENABLED_KEY) ?: true
        _mpvDemuxerMaxBytesMb.value = loadString?.invoke(MPV_DEMUXER_MAX_BYTES_MB_KEY)?.toIntOrNull()?.coerceIn(32, 512) ?: 160
        _mpvDemuxerMaxBackBytesMb.value = loadString?.invoke(MPV_DEMUXER_MAX_BACK_BYTES_MB_KEY)?.toIntOrNull()?.coerceIn(16, 256) ?: 80
        _mpvReadaheadSecs.value = loadString?.invoke(MPV_READAHEAD_SECS_KEY)?.toIntOrNull()?.coerceIn(10, 300) ?: 80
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
    fun setDisableProfanityForAnime(enabled: Boolean) = update(_disableProfanityForAnime, DISABLE_PROFANITY_FOR_ANIME_KEY, enabled)
    fun setDubtitles(enabled: Boolean) = update(_dubtitles, DUBTITLES_KEY, enabled)
    fun setDubtitlesAnimeOnly(enabled: Boolean) = update(_dubtitlesAnimeOnly, DUBTITLES_ANIME_ONLY_KEY, enabled)
    fun setDubtitleAutoSwitch(enabled: Boolean) = update(_dubtitleAutoSwitch, DUBTITLE_AUTO_SWITCH_KEY, enabled)
    fun setShareAiDubtitles(enabled: Boolean) = update(_shareAiDubtitles, SHARE_AI_DUBTITLES_KEY, enabled)
    fun setAiProofreader(enabled: Boolean) = update(_aiProofreader, AI_PROOFREADER_KEY, enabled)
    fun setPreferDubSources(enabled: Boolean) = update(_preferDubSources, PREFER_DUB_SOURCES_KEY, enabled)
    fun setLastUsed(enabled: Boolean) = update(_lastUsed, LAST_USED_KEY, enabled)
    fun setShowPresumedIncorrectSubtitles(enabled: Boolean) = update(_showPresumedIncorrectSubtitles, SHOW_PRESUMED_INCORRECT_SUBS_KEY, enabled)
    fun setParallelConnectionsEnabled(enabled: Boolean) = update(_parallelConnectionsEnabled, PARALLEL_CONNECTIONS_ENABLED_KEY, enabled)
    fun setMpvCacheEnabled(enabled: Boolean) = update(_mpvCacheEnabled, MPV_CACHE_ENABLED_KEY, enabled)

    fun setParallelConnectionCount(count: Int) = updateInt(_parallelConnectionCount, PARALLEL_CONNECTION_COUNT_KEY, count.coerceIn(2, 12))
    fun setParallelChunkSizeKb(kb: Int) = updateInt(_parallelChunkSizeKb, PARALLEL_CHUNK_SIZE_KB_KEY, kb.coerceIn(512, 16384))
    fun setMpvDemuxerMaxBytesMb(mb: Int) = updateInt(_mpvDemuxerMaxBytesMb, MPV_DEMUXER_MAX_BYTES_MB_KEY, mb.coerceIn(32, 512))
    fun setMpvDemuxerMaxBackBytesMb(mb: Int) = updateInt(_mpvDemuxerMaxBackBytesMb, MPV_DEMUXER_MAX_BACK_BYTES_MB_KEY, mb.coerceIn(16, 256))
    fun setMpvReadaheadSecs(secs: Int) = updateInt(_mpvReadaheadSecs, MPV_READAHEAD_SECS_KEY, secs.coerceIn(10, 300))

    fun resetBufferAndNetworkDefaults() {
        setMpvCacheEnabled(true)
        setMpvDemuxerMaxBytesMb(160)
        setMpvDemuxerMaxBackBytesMb(80)
        setMpvReadaheadSecs(80)
        setParallelConnectionsEnabled(true)
        setParallelConnectionCount(4)
        setParallelChunkSizeKb(16384)
    }

    fun setSubtitlesPerAddon(limit: Int) = updateInt(_subtitlesPerAddon, SUBTITLES_PER_ADDON_KEY, limit.coerceIn(0, 50))

    private fun updateInt(state: MutableStateFlow<Int>, key: String, value: Int) {
        ensureLoaded()
        if (state.value == value) return
        state.value = value
        saveString?.invoke(key, value.toString())
        publishSnapshot()
    }

    fun applyRecommendedSettings() {
        setRemoveProfanity(true)
        setMuteSwears(true)
        setListenToAudio(true)
        setListenToEverything(true)
        setExpectSwears(true)
        setNoisySceneWholeLine(false)
        setHeadStart(true)
        setDisableProfanityForAnime(true)
        setDubtitles(true)
        setDubtitlesAnimeOnly(true)
        setDubtitleAutoSwitch(true)
        setShareAiDubtitles(true)
        setAiProofreader(true)
        setPreferDubSources(true)
        setLastUsed(true)
        setSubtitlesPerAddon(0)
        setShowPresumedIncorrectSubtitles(false)
        setParallelConnectionsEnabled(true)
        setParallelConnectionCount(4)
        setParallelChunkSizeKb(16384)
        setMpvCacheEnabled(true)
        setMpvDemuxerMaxBytesMb(160)
        setMpvDemuxerMaxBackBytesMb(80)
        setMpvReadaheadSecs(80)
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
            disableProfanityForAnime = _disableProfanityForAnime.value,
            dubtitles = _dubtitles.value,
            dubtitlesAnimeOnly = _dubtitlesAnimeOnly.value,
            dubtitleAutoSwitch = _dubtitleAutoSwitch.value,
            shareAiDubtitles = _shareAiDubtitles.value,
            aiProofreader = _aiProofreader.value,
            preferDubSources = _preferDubSources.value,
            lastUsed = _lastUsed.value,
            subtitlesPerAddon = _subtitlesPerAddon.value,
            showPresumedIncorrectSubtitles = _showPresumedIncorrectSubtitles.value,
            parallelConnectionsEnabled = _parallelConnectionsEnabled.value,
            parallelConnectionCount = _parallelConnectionCount.value,
            parallelChunkSizeKb = _parallelChunkSizeKb.value,
            mpvCacheEnabled = _mpvCacheEnabled.value,
            mpvDemuxerMaxBytesMb = _mpvDemuxerMaxBytesMb.value,
            mpvDemuxerMaxBackBytesMb = _mpvDemuxerMaxBackBytesMb.value,
            mpvReadaheadSecs = _mpvReadaheadSecs.value,
        )
    }

    fun matcher(): ProfanityMatcher = ProfanityMatcher.standard()
}
