package top.wkbin.tianxuan.core.plugin

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import top.wkbin.tianxuan.core.datastore.settingsDataStore
import top.wkbin.tianxuan.core.plugin.InstalledRemotePlugin

/**
 * Lưu danh sách plugin cài từ kho ngoài vào DataStore dưới dạng JSON.
 * Không lưu mã thực thi, chỉ lưu manifest + trạng thái bật/tắt.
 */
class RemotePluginStore(
    private val context: Context,
    private val json: Json,
) {
    companion object {
        private val KEY = stringPreferencesKey("remote_installed_plugins")
        private val serializer = ListSerializer(InstalledRemotePlugin.serializer())
    }

    val plugins: Flow<List<InstalledRemotePlugin>> = context.settingsDataStore.data.map { prefs ->
        val raw = prefs[KEY].orEmpty()
        if (raw.isBlank()) emptyList()
        else runCatching { json.decodeFromString(serializer, raw) }.getOrDefault(emptyList())
    }

    suspend fun upsert(plugin: InstalledRemotePlugin) {
        context.settingsDataStore.edit { prefs ->
            val current = runCatching {
                json.decodeFromString(serializer, prefs[KEY].orEmpty().ifBlank { "[]" })
            }.getOrDefault(emptyList())
            val next = current.filterNot { it.manifest.id == plugin.manifest.id } + plugin
            prefs[KEY] = json.encodeToString(serializer, next)
        }
    }

    suspend fun remove(pluginId: String) {
        context.settingsDataStore.edit { prefs ->
            val current = runCatching {
                json.decodeFromString(serializer, prefs[KEY].orEmpty().ifBlank { "[]" })
            }.getOrDefault(emptyList())
            prefs[KEY] = json.encodeToString(serializer, current.filterNot { it.manifest.id == pluginId })
        }
    }

    suspend fun setEnabled(pluginId: String, enabled: Boolean) {
        context.settingsDataStore.edit { prefs ->
            val current = runCatching {
                json.decodeFromString(serializer, prefs[KEY].orEmpty().ifBlank { "[]" })
            }.getOrDefault(emptyList())
            val next = current.map {
                if (it.manifest.id == pluginId) it.copy(isEnabled = enabled) else it
            }
            prefs[KEY] = json.encodeToString(serializer, next)
        }
    }
}
