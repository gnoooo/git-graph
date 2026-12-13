package com.github.contributions.github_contributions_widget

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keeps the GitHub token encrypted with an AES key that lives in the Android
 * Keystore: the key can't be read out of the device, so the stored token is
 * useless without it, in a backup or a copy of the app's files alike.
 */
object TokenStore {
    private const val TAG = "TokenStore"
    private const val KEY_ALIAS = "gitgraph_github_token"
    private const val PREFS = "gitgraph_secure"
    private const val TOKEN_KEY = "github_token"
    private const val GCM_IV_LENGTH = 12
    private const val GCM_TAG_BITS = 128

    // Where versions before this one kept the token, in plain text
    private const val LEGACY_PREFS = "FlutterSharedPreferences"
    private const val LEGACY_KEY = "flutter.github_token"

    @Synchronized
    fun save(context: Context, token: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.iv + cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(TOKEN_KEY, Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .apply()
    }

    @Synchronized
    fun get(context: Context): String? {
        migrateLegacy(context)
        val stored = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(TOKEN_KEY, null) ?: return null
        return try {
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                key(),
                GCMParameterSpec(GCM_TAG_BITS, bytes, 0, GCM_IV_LENGTH)
            )
            String(cipher.doFinal(bytes, GCM_IV_LENGTH, bytes.size - GCM_IV_LENGTH), Charsets.UTF_8)
        } catch (e: Exception) {
            // E.g. restored from a backup on another device, where the key doesn't exist:
            // the user has to enter the token again
            Log.w(TAG, "The stored token can't be decrypted", e)
            null
        }
    }

    @Synchronized
    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(TOKEN_KEY).apply()
        context.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE).edit().remove(LEGACY_KEY).apply()
    }

    /** Moves a token saved in plain text by an earlier version into the encrypted store. */
    private fun migrateLegacy(context: Context) {
        val legacy = context.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
        val token = legacy.getString(LEGACY_KEY, null) ?: return
        if (token.isNotEmpty()) save(context, token)
        legacy.edit().remove(LEGACY_KEY).apply()
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }
}
