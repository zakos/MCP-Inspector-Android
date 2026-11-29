package com.example.mcpinspector.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

// internal (not private) so same-module unit tests can seed/clear raw DataStore state.
internal val Context.dataStore by preferencesDataStore(name = "server_profiles")

/** Persists [ServerProfile]s in DataStore; header values are sealed via [HeaderCipher]. */
class ProfileStore(
    private val context: Context,
    /** Test seam: lets unit tests inject a fake cipher instead of the real Android Keystore setup. */
    private val cipher: HeaderCipher = TokenCrypto,
) {
    init {
        if (cipher === TokenCrypto) TokenCrypto.init(context)
    }

    private val profilesKey = stringPreferencesKey("profiles_json")
    private val json = Json { ignoreUnknownKeys = true }

    val profiles: Flow<List<ServerProfile>> = context.dataStore.data.map { prefs ->
        decode(prefs[profilesKey])
    }

    suspend fun upsert(profile: ServerProfile) {
        context.dataStore.edit { prefs ->
            // Csak a header értékek mennek titkosítva; a kulcsok (header nevek) plaintextek.
            val toStore = profile.copy(headers = profile.headers.mapValues { (_, v) -> cipher.encrypt(v) })
            val updated = decode(prefs[profilesKey]).filterNot { it.id == profile.id } + toStore
            prefs[profilesKey] = json.encodeToString(updated)
        }
    }

    suspend fun delete(id: String) {
        context.dataStore.edit { prefs ->
            val updated = decode(prefs[profilesKey]).filterNot { it.id == id }
            prefs[profilesKey] = json.encodeToString(updated)
        }
    }

    private fun decode(raw: String?): List<ServerProfile> {
        if (raw == null) return emptyList()
        return runCatching { json.decodeFromString<List<ServerProfile>>(raw) }.getOrDefault(emptyList())
            .map { it.copy(headers = it.headers.mapValues { (_, v) -> cipher.decrypt(v) }) }
    }
}
