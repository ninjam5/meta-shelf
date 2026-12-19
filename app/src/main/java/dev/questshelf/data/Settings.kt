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
    }
}
