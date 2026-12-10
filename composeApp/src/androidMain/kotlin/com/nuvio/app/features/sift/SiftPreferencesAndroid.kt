package com.nuvio.app.features.sift

import android.content.Context
import com.nuvio.app.core.storage.ProfileScopedKey

internal object SiftPreferencesAndroid {
    private const val preferencesName = "nuvio_sift_settings"

    fun initialize(context: Context) {
        val preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
        SiftPreferencesRepository.installPersistence(
            load = { key ->
                val scoped = ProfileScopedKey.of(key)
                if (preferences.contains(scoped)) preferences.getBoolean(scoped, false) else null
            },
            save = { key, enabled ->
                preferences.edit().putBoolean(ProfileScopedKey.of(key), enabled).apply()
            },
            loadString = { key ->
                preferences.getString(ProfileScopedKey.of(key), null)
            },
            saveString = { key, value ->
                preferences.edit().putString(ProfileScopedKey.of(key), value).apply()
            },
        )
    }
}
