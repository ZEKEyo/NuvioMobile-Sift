package com.nuvio.app.features.sift

import com.nuvio.app.core.storage.ProfileScopedKey
import platform.Foundation.NSUserDefaults

/** Sift settings on iOS, stored per profile in NSUserDefaults. */
internal object SiftPreferencesIos {
    private var installed = false

    fun initialize() {
        if (installed) return
        installed = true
        SiftPreferencesRepository.installPersistence(
            load = { key ->
                val defaults = NSUserDefaults.standardUserDefaults
                val scoped = ProfileScopedKey.of(key)
                if (defaults.objectForKey(scoped) != null) defaults.boolForKey(scoped) else null
            },
            save = { key, enabled ->
                NSUserDefaults.standardUserDefaults.setBool(enabled, forKey = ProfileScopedKey.of(key))
            },
            loadString = { key ->
                NSUserDefaults.standardUserDefaults.stringForKey(ProfileScopedKey.of(key))
            },
            saveString = { key, value ->
                NSUserDefaults.standardUserDefaults.setObject(value, forKey = ProfileScopedKey.of(key))
            },
        )
    }
}
