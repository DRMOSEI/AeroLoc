package io.github.aeroloc.xposed.hook

import android.content.SharedPreferences

/** One subscription per module generation, including when the service is late during boot. */
internal class HookPreferences(
    private val state: HookConfigState,
    private val onChange: (String?, Throwable?) -> Unit
) : SharedPreferences.OnSharedPreferenceChangeListener {
    @Volatile private var source: SharedPreferences? = null
    private var retired = false

    val connected: Boolean get() = source != null

    @Synchronized
    fun connect(lateStartAtMs: Long?, getPrefs: () -> SharedPreferences) {
        if (retired || connected) return
        val prefs = getPrefs()
        try {
            // Subscribe before reading. Callbacks on other threads wait for the initial snapshot.
            prefs.registerOnSharedPreferenceChangeListener(this)
            state.updateFromPreferences(prefs)
            if (lateStartAtMs != null && state.rawEnabled) {
                // A user may have re-applied the config while the service was unavailable.
                // Keep protection for old, missing or implausible timestamps.
                val updatedAt = state.snapshot.updatedAt
                if (updatedAt <= lateStartAtMs || updatedAt > System.currentTimeMillis()) {
                    state.armSoftRebootFuse()
                }
            }
            source = prefs
        } catch (error: Throwable) {
            runCatching { prefs.unregisterOnSharedPreferenceChangeListener(this) }
            throw error
        }
    }

    @Synchronized
    override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) {
        if (prefs !== source) return
        val error = runCatching { state.updateSingleKey(prefs, key) }.exceptionOrNull()
        onChange(key, error)
    }

    @Synchronized
    fun close() {
        retired = true
        val prefs = source ?: return
        source = null
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(this) }
    }
}
