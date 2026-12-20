package dev.questshelf.data

import android.content.Context
import androidx.core.content.edit
import dev.questshelf.SettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class Settings(context: Context) : SettingsStore {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val _catalogUrl = MutableStateFlow(prefs.getString(KEY_CATALOG_URL, "").orEmpty())

    /** Address of the catalog JSON. Blank means the built-in demo catalog. */
    override val catalogUrl: StateFlow<String> = _catalogUrl.asStateFlow()

    override fun setCatalogUrl(value: String) {
        val trimmed = value.trim()
        prefs.edit().putString(KEY_CATALOG_URL, trimmed).apply()
        _catalogUrl.value = trimmed
    }

    private val _playfulMessages = MutableStateFlow(prefs.getBoolean(KEY_PLAYFUL, true))

    /** Whether a light second line is shown under some waits and successes. On unless turned off. */
    override val playfulMessages: StateFlow<Boolean> = _playfulMessages.asStateFlow()

    override fun setPlayfulMessages(on: Boolean) {
        prefs.edit { putBoolean(KEY_PLAYFUL, on) }
        _playfulMessages.value = on
    }

    private val _welcomeSeen = MutableStateFlow(prefs.getBoolean(KEY_WELCOME_SEEN, false))

    /** The first-run welcome on the Library was dismissed. */
    override val welcomeSeen: StateFlow<Boolean> = _welcomeSeen.asStateFlow()

    override fun setWelcomeSeen() {
        prefs.edit { putBoolean(KEY_WELCOME_SEEN, true) }
        _welcomeSeen.value = true
    }

    private val _vrpMirrorEnabled = MutableStateFlow(prefs.getBoolean(KEY_VRP_ENABLED, false))

    /** Whether the library comes from the Rookie mirror. Off unless turned on. */
    override val vrpMirrorEnabled: StateFlow<Boolean> = _vrpMirrorEnabled.asStateFlow()

    override fun setVrpMirrorEnabled(on: Boolean) {
        prefs.edit { putBoolean(KEY_VRP_ENABLED, on) }
        _vrpMirrorEnabled.value = on
    }

    private val _vrpMirrorUrl =
        MutableStateFlow(prefs.getString(KEY_VRP_URL, VrpMirror.DEFAULT_BASE_URL).orEmpty())

    /** The mirror's root address, defaulting to the one measured live. */
    override val vrpMirrorUrl: StateFlow<String> = _vrpMirrorUrl.asStateFlow()

    override fun setVrpMirrorUrl(value: String) {
        val trimmed = value.trim()
        prefs.edit().putString(KEY_VRP_URL, trimmed).apply()
        _vrpMirrorUrl.value = trimmed
    }

    private val _vrpApiKey =
        MutableStateFlow(prefs.getString(KEY_VRP_KEY, VrpMirror.DEFAULT_API_KEY).orEmpty())

    /** The mirror's API key. A secret, kept in this private file and never logged. */
    override val vrpApiKey: StateFlow<String> = _vrpApiKey.asStateFlow()

    override fun setVrpApiKey(value: String) {
        val trimmed = value.trim()
        prefs.edit().putString(KEY_VRP_KEY, trimmed).apply()
        _vrpApiKey.value = trimmed
    }

    private val _vrpPassword =
        MutableStateFlow(prefs.getString(KEY_VRP_PASSWORD, VrpMirror.DEFAULT_PASSWORD).orEmpty())

    /** The archive password, as a person types it. A secret, kept in this private file and never logged. */
    override val vrpArchivePassword: StateFlow<String> = _vrpPassword.asStateFlow()

    override fun setVrpArchivePassword(value: String) {
        val trimmed = value.trim()
        prefs.edit().putString(KEY_VRP_PASSWORD, trimmed).apply()
        _vrpPassword.value = trimmed
    }

    /** When the catalog from [source] (a source label) last loaded successfully, in ms since 1970; null if never. */
    fun lastCatalogCheck(source: String): Long? =
        if (prefs.getString(KEY_CHECK_SOURCE, null) == source) prefs.getLong(KEY_CHECK_TIME, 0).takeIf { it > 0 } else null

    fun setLastCatalogCheck(source: String, at: Long) {
        prefs.edit().putString(KEY_CHECK_SOURCE, source).putLong(KEY_CHECK_TIME, at).apply()
    }

    private companion object {
        const val KEY_CATALOG_URL = "catalogUrl"
        const val KEY_CHECK_SOURCE = "lastCheckSource"
        const val KEY_CHECK_TIME = "lastCheckTime"
        const val KEY_PLAYFUL = "playfulMessages"
        const val KEY_WELCOME_SEEN = "welcomeSeen"
        const val KEY_VRP_ENABLED = "vrpMirrorEnabled"
        const val KEY_VRP_URL = "vrpMirrorUrl"
        const val KEY_VRP_KEY = "vrpApiKey"
        const val KEY_VRP_PASSWORD = "vrpArchivePassword"
    }
}
