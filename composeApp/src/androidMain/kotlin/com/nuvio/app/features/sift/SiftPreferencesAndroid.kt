package com.nuvio.app.features.sift

import android.content.Context
import com.nuvio.app.core.storage.ProfileScopedKey

internal object SiftPreferencesAndroid {
    private const val preferencesName = "nuvio_sift_settings"
    private const val removeProfanityKey = "sift_clean_swears"

    fun initialize(context: Context) {
        val preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
        SiftPreferencesRepository.installPersistence(
            loadRemoveProfanity = {
                val key = ProfileScopedKey.of(removeProfanityKey)
                if (preferences.contains(key)) preferences.getBoolean(key, false) else null
            },
            saveRemoveProfanity = { enabled ->
                preferences
                    .edit()
                    .putBoolean(ProfileScopedKey.of(removeProfanityKey), enabled)
                    .apply()
            },
        )
    }
}
