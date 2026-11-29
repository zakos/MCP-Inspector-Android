package com.example.mcpinspector.data

import android.content.Context
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import java.util.Base64

/** Seals/unseals profile header values (bearer tokenek, API kulcsok). Fake-cachable for unit tests. */
interface HeaderCipher {
    fun encrypt(plaintext: String): String
    fun decrypt(ciphertext: String): String
}

/**
 * AEAD-titkosítás a profile header értékekhez a Tink AndroidKeystore-integrációjával.
 *
 * Master key az Android Keystore-ban; a Tink keyset a fájlrendszerben, Keystore-ral
 * titkosítva (AES256_GCM_SIV - kis blobra ideális AEAD). A DataStore-réteg marad:
 * csak a header *értékek* mennek titkosítva, a kulcsok (header nevek) plaintextek.
 *
 * A Tink használatának oka: az androidx.security:security-crypto
 * (EncryptedSharedPreferences) deprecation alatt áll, a Jetpack maga is a Tinkre irányít.
 */
object TokenCrypto : HeaderCipher {
    private const val KEYSET_NAME = "mcp_profile_token_keyset"
    private const val PREF_FILE = "mcp_profile_token_keyset_prefs"
    private const val MASTER_KEY_URI = "android-keystore://mcp_profile_token_master"

    private lateinit var context: Context
    private val aead: Aead by lazy {
        AeadConfig.register()
        AndroidKeysetManager.Builder()
            .withSharedPref(context, KEYSET_NAME, PREF_FILE)
            .withKeyTemplate(KeyTemplates.get("AES256_GCM_SIV"))
            .withMasterKeyUri(MASTER_KEY_URI)
            .build()
            .keysetHandle
            .getAead(KeyTemplates.get("AES256_GCM_SIV"))
    }

    /** Early init from Application.onCreate / ProfileStore construction; forces lazy keystore setup. */
    fun init(context: Context) {
        this.context = context.applicationContext
    }

    override fun encrypt(plaintext: String): String =
        Base64.getUrlEncoder().encodeToString(aead.encrypt(plaintext.toByteArray(Charsets.UTF_8), null))

    /**
     * Falls back to the raw value when decryption fails: a plaintext value written by an
     * older app version is not valid ciphertext, so we return it unchanged instead of
     * dropping the token. Fully-fresh installs only ever store ciphertext.
     */
    override fun decrypt(ciphertext: String): String {
        val bytes = runCatching { Base64.getUrlDecoder().decode(ciphertext) }.getOrNull() ?: return ciphertext
        return runCatching { String(aead.decrypt(bytes, null), Charsets.UTF_8) }.getOrDefault(ciphertext)
    }
}
