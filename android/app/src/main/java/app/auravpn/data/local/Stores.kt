package app.auravpn.data.local

import android.content.Context
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import app.auravpn.domain.SessionRecord
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.Serializable

data class AppSettings(
    val onboarded: Boolean = false,
    val autoConnectOnLaunch: Boolean = false,
    val autoReconnect: Boolean = true,
    val lastServerId: String? = null,
    /** null = automatic (best available). */
    val selectedServerId: String? = null,
    val favorites: Set<String> = emptySet(),
    val recents: List<String> = emptyList(),
    val historyEnabled: Boolean = true,
)

private val Context.settingsStore by preferencesDataStore("aura_settings")

/** Only preferences and the user's own local history live here: no browsing data, no DNS names, no identifiers. */
class SettingsRepository(private val context: Context) {
    private object K {
        val onboarded = booleanPreferencesKey("onboarded"); val autoLaunch = booleanPreferencesKey("auto_connect_launch")
        val autoReconnect = booleanPreferencesKey("auto_reconnect"); val last = stringPreferencesKey("last_server"); val selected = stringPreferencesKey("selected_server")
        val favs = stringSetPreferencesKey("favorites"); val recents = stringPreferencesKey("recents"); val history = booleanPreferencesKey("history_enabled")
    }

    val flow: Flow<AppSettings> = context.settingsStore.data.map { p ->
        AppSettings(p[K.onboarded] ?: false, p[K.autoLaunch] ?: false, p[K.autoReconnect] ?: true, p[K.last], p[K.selected], p[K.favs] ?: emptySet(),
            p[K.recents]?.split(',')?.filter { it.isNotBlank() } ?: emptyList(), p[K.history] ?: true)
    }

    suspend fun selectServer(id: String?) { context.settingsStore.edit { if (id == null) it.remove(K.selected) else it[K.selected] = id } }
    suspend fun setOnboarded() { context.settingsStore.edit { it[K.onboarded] = true } }
    suspend fun setAutoConnectOnLaunch(v: Boolean) { context.settingsStore.edit { it[K.autoLaunch] = v } }
    suspend fun setAutoReconnect(v: Boolean) { context.settingsStore.edit { it[K.autoReconnect] = v } }
    suspend fun setHistoryEnabled(v: Boolean) { context.settingsStore.edit { it[K.history] = v } }
    suspend fun toggleFavorite(id: String) { context.settingsStore.edit { val s = (it[K.favs] ?: emptySet()).toMutableSet(); if (!s.add(id)) s.remove(id); it[K.favs] = s } }
    suspend fun recordUse(id: String) {
        context.settingsStore.edit { p ->
            val r = (listOf(id) + (p[K.recents]?.split(',') ?: emptyList()).filter { it != id && it.isNotBlank() }).take(5)
            p[K.recents] = r.joinToString(","); p[K.last] = id
        }
    }
    suspend fun clearUsage() { context.settingsStore.edit { it.remove(K.recents); it.remove(K.last); it.remove(K.selected) } }
}

private val Context.historyStore by preferencesDataStore("aura_history")

@Serializable data class RecordDto(val id: String, val label: String, val start: Long, val dur: Long, val rx: Long, val tx: Long, val end: String)

/** Local-only session list (duration and byte counters). Capped, and clearable from Settings. */
class HistoryRepository(private val context: Context) {
    private val key = stringPreferencesKey("records")
    private val json = Json { ignoreUnknownKeys = true }
    private val ser = ListSerializer(RecordDto.serializer())

    val flow: Flow<List<SessionRecord>> = context.historyStore.data.map { p ->
        runCatching { json.decodeFromString(ser, p[key] ?: "[]") }.getOrDefault(emptyList()).map { SessionRecord(it.id, it.label, it.start, it.dur, it.rx, it.tx, it.end) }
    }

    suspend fun add(r: SessionRecord) {
        context.historyStore.edit { p ->
            val cur = runCatching { json.decodeFromString(ser, p[key] ?: "[]") }.getOrDefault(emptyList())
            p[key] = json.encodeToString(ser, (listOf(RecordDto(r.id, r.serverLabel, r.startedAtEpochMs, r.durationSec, r.rxBytes, r.txBytes, r.endReason)) + cur).take(MAX))
        }
    }
    suspend fun clear() { context.historyStore.edit { it.remove(key) } }

    companion object { const val MAX = 100 }
}
