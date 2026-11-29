package com.example.mcpinspector.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Reversible fake cipher standing in for [TokenCrypto] (the real Android Keystore setup
 * does not run under Robolectric). Mirrors TokenCrypto's fallback behaviour: anything
 * that is not recognized as our ciphertext is returned unchanged.
 */
private object FakeHeaderCipher : HeaderCipher {
    private const val PREFIX = "enc:"

    override fun encrypt(plaintext: String): String = PREFIX + plaintext.reversed()

    override fun decrypt(ciphertext: String): String =
        if (ciphertext.startsWith(PREFIX)) ciphertext.removePrefix(PREFIX).reversed() else ciphertext
}

/**
 * Robolectric tests for [ProfileStore]'s DataStore-backed persistence.
 *
 * Needs two small refactors:
 * - `Context.dataStore` in ProfileStore.kt is `internal` (not private), so tests can seed/clear it.
 * - ProfileStore takes a `cipher: HeaderCipher` parameter; tests inject [FakeHeaderCipher]
 *   instead of the real TokenCrypto (Android Keystore does not run under Robolectric).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProfileStoreTest {

    private val profilesKey = stringPreferencesKey("profiles_json")

    private fun context(): Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `corrupt stored json yields an empty list instead of crashing`() = runBlocking {
        val store = ProfileStore(context(), cipher = FakeHeaderCipher)

        // Seed the store with garbage: a failed decode must degrade to an empty list, never throw.
        context().dataStore.edit { prefs ->
            prefs[profilesKey] = "}{ definitely not a json array"
        }

        assertEquals(emptyList<ServerProfile>(), store.profiles.first())
    }

    @Test
    fun `upsert with the same id replaces the profile instead of duplicating`() = runBlocking {
        val store = ProfileStore(context(), cipher = FakeHeaderCipher)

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

    @Test
    fun `header values are stored encrypted and decrypted on read`() = runBlocking {
        val store = ProfileStore(context(), cipher = FakeHeaderCipher)
        context().dataStore.edit { it.clear() }

        val token = "secret-bearer-token"
        store.upsert(ServerProfile(id = "cipher-id", name = "sec", url = "https://c.example/mcp", headers = mapOf("Authorization" to token)))

        // Raw DataStore must never contain the plaintext token - only the cipher output.
        val raw = context().dataStore.data.first()[profilesKey]!!
        assertTrue(raw.contains("enc:"))
        assertTrue(!raw.contains(token))

        // The flow returns the decrypted value again.
        val read = store.profiles.first().single()
        assertEquals("secret-bearer-token", read.headers["Authorization"])
    }

    @Test
    fun `legacy plaintext header value passes through the cipher fallback unchanged`() = runBlocking {
        val store = ProfileStore(context(), cipher = FakeHeaderCipher)
        context().dataStore.edit { it.clear() }

        // Simulate a value written by an older app version (plaintext, not cipher output).
        val legacy = "not-a-prefix-value"
        context().dataStore.edit { prefs ->
            prefs[profilesKey] = "[{\"id\":\"legacy-id\",\"name\":\"legacy\",\"url\":\"https://l.example/mcp\",\"headers\":{\"Authorization\":\"$legacy\"}}]"
        }

        val read = store.profiles.first().single()
        assertEquals(legacy, read.headers["Authorization"])
    }
}
