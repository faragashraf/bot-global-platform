package com.botglobal.nqrb.app

import com.botglobal.mobile.platform.preferences.PreferenceStore
import platform.Foundation.NSUserDefaults

internal class IosPreferenceStore(
    namespace: String,
    private val defaults: NSUserDefaults = NSUserDefaults.standardUserDefaults,
) : PreferenceStore {
    private val prefix = "$namespace."

    override fun string(key: String): String? =
        defaults.stringForKey(prefix + key)

    override fun putString(key: String, value: String) {
        defaults.setObject(value, forKey = prefix + key)
    }

    override fun boolean(key: String): Boolean? {
        val storageKey = prefix + key
        return if (defaults.objectForKey(storageKey) == null) null else defaults.boolForKey(storageKey)
    }

    override fun putBoolean(key: String, value: Boolean) {
        defaults.setBool(value, forKey = prefix + key)
    }
}
