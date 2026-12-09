package com.nuvio.app.features.sift

import com.nuvio.app.features.profiles.ProfileRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Sift-owned preference state.
 *
 * Persistence is installed by the platform (NSUserDefaults on iOS, SharedPreferences on Android)
 * so Sift settings stay decoupled from upstream Nuvio's PlayerSettingsStorage schema.
 */
object SiftPreferencesRepository {
    const val REMOVE_PROFANITY_KEY = "sift_clean_swears"
    const val MUTE_SWEARS_KEY = "sift_mute_swears"

    private val _removeProfanity = MutableStateFlow(false)
    val removeProfanity: StateFlow<Boolean> = _removeProfanity.asStateFlow()

    // On by default: muting only happens while Remove Profanity is on.
    private val _muteSwears = MutableStateFlow(true)

    /** Mutes the audio while a subtitle line with a swear is on screen. Needs [removeProfanity]. */
    val muteSwears: StateFlow<Boolean> = _muteSwears.asStateFlow()

    private var loadedProfileId: Int? = null
    private var load: ((key: String) -> Boolean?)? = null
    private var save: ((key: String, value: Boolean) -> Unit)? = null

    fun installPersistence(
        load: (key: String) -> Boolean?,
        save: (key: String, value: Boolean) -> Unit,
    ) {
        this.load = load
        this.save = save
        loadedProfileId = null
    }

    fun ensureLoaded() {
        val profileId = ProfileRepository.activeProfileId
        if (loadedProfileId == profileId) return
        _removeProfanity.value = load?.invoke(REMOVE_PROFANITY_KEY) ?: false
        _muteSwears.value = load?.invoke(MUTE_SWEARS_KEY) ?: true
        loadedProfileId = profileId
    }

    fun setRemoveProfanity(enabled: Boolean) = update(_removeProfanity, REMOVE_PROFANITY_KEY, enabled)

    fun setMuteSwears(enabled: Boolean) = update(_muteSwears, MUTE_SWEARS_KEY, enabled)

    private fun update(state: MutableStateFlow<Boolean>, key: String, enabled: Boolean) {
        ensureLoaded()
        if (state.value == enabled) return
        state.value = enabled
        save?.invoke(key, enabled)
    }

    fun matcher(): ProfanityMatcher = ProfanityMatcher.standard()
}
