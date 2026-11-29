package com.example.mcpinspector.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Robolectric tests for [ProfileStore]'s DataStore-backed persistence.
 *
 * Needs the small refactor that makes the raw DataStore reachable from tests:
 * `Context.dataStore` in ProfileStore.kt is now `internal` instead of `private`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProfileStoreTest {

    private val profilesKey = stringPreferencesKey("profiles_json")

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `corrupt stored json yields an empty list instead of crashing`() = runBlocking {
        val store = ProfileStore(context())

        // Seed the store with garbage: a failed decode must degrade to an empty list, never throw.
        context().dataStore.edit { prefs ->
            prefs[profilesKey] = "}{ definitely not a json array"
        }

        assertEquals(emptyList<ServerProfile>(), store.profiles.first())
    }

    @Test
    fun `upsert with the same id replaces the profile instead of duplicating`() = runBlocking {
        val store = ProfileStore(context())

        // Robolectric shares one DataStore singleton across tests: reset to a known baseline.
        context().dataStore.edit { it.clear() }

        val id = "fixed-id"
        store.upsert(ServerProfile(id = id, name = "first", url = "https://a.example/mcp"))
        store.upsert(ServerProfile(id = id, name = "second", url = "https://b.example/mcp"))

        val profiles = store.profiles.first()
        assertEquals(1, profiles.size)
        assertEquals("second", profiles[0].name)
        assertEquals("https://b.example/mcp", profiles[0].url)

        store.delete(id)
        assertEquals(emptyList<ServerProfile>(), store.profiles.first())
    }
}
