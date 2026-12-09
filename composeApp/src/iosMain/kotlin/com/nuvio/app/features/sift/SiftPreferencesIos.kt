package com.nuvio.app.features.sift

import com.nuvio.app.core.storage.ProfileScopedKey
import platform.Foundation.NSUserDefaults

/** Sift settings on iOS, stored per profile in NSUserDefaults. */
internal object SiftPreferencesIos {
    private const val removeProfanityKey = "sift_clean_swears"

    private var installed = false

    fun initialize() {
        if (installed) return
        installed = true
        SiftPreferencesRepository.installPersistence(
            loadRemoveProfanity = {
                val defaults = NSUserDefaults.standardUserDefaults
                val key = ProfileScopedKey.of(removeProfanityKey)
                if (defaults.objectForKey(key) != null) defaults.boolForKey(key) else null
            },
            saveRemoveProfanity = { enabled ->
                NSUserDefaults.standardUserDefaults.setBool(
                    enabled,
                    forKey = ProfileScopedKey.of(removeProfanityKey),
                )
            },
        )
    }
}
