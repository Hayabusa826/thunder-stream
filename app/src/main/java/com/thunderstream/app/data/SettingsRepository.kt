package com.thunderstream.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "thunder_settings")

data class AppSettings(
    val openSubtitlesApiKey: String = "",
    val subDlApiKey: String = "",
    val assrtToken: String = "",
    val preferredSubtitleLang: String = "zh", // zh, en, all
    val maxBtConnections: Int = 400,
    val defaultSubtitleFontSizeSp: Int = 20
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val OPENSUBTITLES_KEY = stringPreferencesKey("opensubtitles_api_key")
        val SUBDL_KEY = stringPreferencesKey("subdl_api_key")
        val ASSRT_TOKEN = stringPreferencesKey("assrt_token")
        val PREFERRED_SUB_LANG = stringPreferencesKey("preferred_sub_lang")
        val MAX_BT_CONNECTIONS = intPreferencesKey("max_bt_connections")
        val SUBTITLE_FONT_SIZE = intPreferencesKey("subtitle_font_size")
    }

    val settingsFlow: Flow<AppSettings> = context.settingsDataStore.data.map { prefs ->
        AppSettings(
            openSubtitlesApiKey = prefs[Keys.OPENSUBTITLES_KEY].orEmpty(),
            subDlApiKey = prefs[Keys.SUBDL_KEY].orEmpty(),
            assrtToken = prefs[Keys.ASSRT_TOKEN].orEmpty(),
            preferredSubtitleLang = prefs[Keys.PREFERRED_SUB_LANG] ?: "zh",
            maxBtConnections = prefs[Keys.MAX_BT_CONNECTIONS] ?: 400,
            defaultSubtitleFontSizeSp = prefs[Keys.SUBTITLE_FONT_SIZE] ?: 20
        )
    }

    suspend fun updateSettings(transform: (AppSettings) -> AppSettings) {
        context.settingsDataStore.edit { prefs ->
            val current = AppSettings(
                openSubtitlesApiKey = prefs[Keys.OPENSUBTITLES_KEY].orEmpty(),
                subDlApiKey = prefs[Keys.SUBDL_KEY].orEmpty(),
                assrtToken = prefs[Keys.ASSRT_TOKEN].orEmpty(),
                preferredSubtitleLang = prefs[Keys.PREFERRED_SUB_LANG] ?: "zh",
                maxBtConnections = prefs[Keys.MAX_BT_CONNECTIONS] ?: 400,
                defaultSubtitleFontSizeSp = prefs[Keys.SUBTITLE_FONT_SIZE] ?: 20
            )
            val updated = transform(current)
            prefs[Keys.OPENSUBTITLES_KEY] = updated.openSubtitlesApiKey.trim()
            prefs[Keys.SUBDL_KEY] = updated.subDlApiKey.trim()
            prefs[Keys.ASSRT_TOKEN] = updated.assrtToken.trim()
            prefs[Keys.PREFERRED_SUB_LANG] = updated.preferredSubtitleLang
            prefs[Keys.MAX_BT_CONNECTIONS] = updated.maxBtConnections.coerceIn(100, 800)
            prefs[Keys.SUBTITLE_FONT_SIZE] = updated.defaultSubtitleFontSizeSp.coerceIn(12, 36)
        }
    }
}
