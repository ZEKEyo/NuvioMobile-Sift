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
    private val _removeProfanity = MutableStateFlow(false)
    val removeProfanity: StateFlow<Boolean> = _removeProfanity.asStateFlow()

    private var loadedProfileId: Int? = null
    private var loadRemoveProfanity: (() -> Boolean?)? = null
    private var saveRemoveProfanity: ((Boolean) -> Unit)? = null

    fun installPersistence(
        loadRemoveProfanity: () -> Boolean?,
        saveRemoveProfanity: (Boolean) -> Unit,
    ) {
        this.loadRemoveProfanity = loadRemoveProfanity
        this.saveRemoveProfanity = saveRemoveProfanity
        loadedProfileId = null
    }

    fun ensureLoaded() {
        val profileId = ProfileRepository.activeProfileId
        if (loadedProfileId == profileId) return
        _removeProfanity.value = loadRemoveProfanity?.invoke() ?: false
        loadedProfileId = profileId
    }

    fun setRemoveProfanity(enabled: Boolean) {
        ensureLoaded()
        if (_removeProfanity.value == enabled) return
        _removeProfanity.value = enabled
        saveRemoveProfanity?.invoke(enabled)
    }

    fun matcher(): ProfanityMatcher = ProfanityMatcher.standard()
}
