package dev.questshelf.data

import android.content.Context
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

    private companion object {
        const val KEY_CATALOG_URL = "catalogUrl"
    }
}
