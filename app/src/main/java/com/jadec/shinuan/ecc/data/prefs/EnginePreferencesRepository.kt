package com.jadec.shinuan.ecc.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.jaDecDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "jadec_engine_prefs"
)

data class EngineSettings(
    val cacheBudgetMb: Int = 64,
    val lowRamStrictMode: Boolean = false,
    val codeFontSizeSp: Int = 12,
    val wordWrapEnabled: Boolean = false,
    val customExportTreeUri: String = "",
    val customExportLabel: String = ""
)

class EnginePreferencesRepository(
    context: Context,
    defaultLowRam: Boolean
) {
    private val dataStore = context.applicationContext.jaDecDataStore

    private object Keys {
        val CACHE_BUDGET_MB = intPreferencesKey("cache_budget_mb")
        val LOW_RAM_STRICT_MODE = booleanPreferencesKey("low_ram_strict_mode")
        val CODE_FONT_SIZE_SP = intPreferencesKey("code_font_size_sp")
        val WORD_WRAP_ENABLED = booleanPreferencesKey("word_wrap_enabled")
        val CUSTOM_EXPORT_TREE_URI = stringPreferencesKey("custom_export_tree_uri")
        val CUSTOM_EXPORT_LABEL = stringPreferencesKey("custom_export_label")
    }

    val settingsFlow: Flow<EngineSettings> = dataStore.data.map { prefs ->
        EngineSettings(
            cacheBudgetMb = prefs[Keys.CACHE_BUDGET_MB] ?: 64,
            lowRamStrictMode = prefs[Keys.LOW_RAM_STRICT_MODE] ?: defaultLowRam,
            codeFontSizeSp = (prefs[Keys.CODE_FONT_SIZE_SP] ?: 12).coerceIn(10, 18),
            wordWrapEnabled = prefs[Keys.WORD_WRAP_ENABLED] ?: false,
            customExportTreeUri = prefs[Keys.CUSTOM_EXPORT_TREE_URI].orEmpty(),
            customExportLabel = prefs[Keys.CUSTOM_EXPORT_LABEL].orEmpty()
        )
    }

    suspend fun setCacheBudgetMb(budgetMb: Int) {
        dataStore.edit { it[Keys.CACHE_BUDGET_MB] = budgetMb.coerceIn(16, 256) }
    }

    suspend fun setLowRamStrictMode(enabled: Boolean) {
        dataStore.edit { it[Keys.LOW_RAM_STRICT_MODE] = enabled }
    }

    suspend fun setCodeFontSizeSp(sizeSp: Int) {
        dataStore.edit { it[Keys.CODE_FONT_SIZE_SP] = sizeSp.coerceIn(10, 18) }
    }

    suspend fun setWordWrapEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.WORD_WRAP_ENABLED] = enabled }
    }

    suspend fun setCustomExportFolder(treeUri: String, label: String) {
        dataStore.edit {
            it[Keys.CUSTOM_EXPORT_TREE_URI] = treeUri
            it[Keys.CUSTOM_EXPORT_LABEL] = label
        }
    }

    suspend fun clearCustomExportFolder() {
        dataStore.edit {
            it.remove(Keys.CUSTOM_EXPORT_TREE_URI)
            it.remove(Keys.CUSTOM_EXPORT_LABEL)
        }
    }
}
