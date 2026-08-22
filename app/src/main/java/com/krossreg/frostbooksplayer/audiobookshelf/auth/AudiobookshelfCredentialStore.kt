package com.krossreg.frostbooksplayer.audiobookshelf.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class AbsCredentials(val accessToken: String, val refreshToken: String?)

interface AudiobookshelfCredentialStore {
    fun credentials(profileId: String): AbsCredentials?
    fun saveCredentials(profileId: String, accessToken: String, refreshToken: String?)
    fun customHeaders(profileId: String): Map<String, String>
    fun saveCustomHeaders(profileId: String, headers: Map<String, String>)
    fun pendingOpenId(): String?
    fun savePendingOpenId(json: String)
    fun clearPendingOpenId()
    fun clear(profileId: String)
}

class KeystoreAudiobookshelfCredentialStore(
    context: Context,
    private val gson: Gson,
) : AudiobookshelfCredentialStore {
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

    override fun credentials(profileId: String): AbsCredentials? = synchronized(this) {
        val access = read("$profileId.access") ?: return null
        AbsCredentials(access, read("$profileId.refresh"))
    }

    override fun saveCredentials(profileId: String, accessToken: String, refreshToken: String?) = synchronized(this) {
        require(accessToken.isNotBlank()) { "Access token must not be empty" }
        write("$profileId.access", accessToken)
        if (refreshToken.isNullOrBlank()) preferences.edit().remove("$profileId.refresh").apply()
        else write("$profileId.refresh", refreshToken)
    }

    override fun customHeaders(profileId: String): Map<String, String> = synchronized(this) {
        val json = read("$profileId.headers") ?: return emptyMap()
        runCatching<Map<String, String>> {
            gson.fromJson(json, object : TypeToken<Map<String, String>>() {}.type)
        }.getOrDefault(emptyMap())
    }

    override fun saveCustomHeaders(profileId: String, headers: Map<String, String>) = synchronized(this) {
        val sanitized = headers.filterKeys { name ->
            name.isNotBlank() && name.lowercase() !in RESERVED_HEADERS
        }
        if (sanitized.isEmpty()) preferences.edit().remove("$profileId.headers").apply()
        else write("$profileId.headers", gson.toJson(sanitized))
    }

    override fun pendingOpenId(): String? = synchronized(this) { read(PENDING_OPENID) }

    override fun savePendingOpenId(json: String) = synchronized(this) { write(PENDING_OPENID, json) }

    override fun clearPendingOpenId() = synchronized(this) {
        preferences.edit().remove(PENDING_OPENID).apply()
    }

    override fun clear(profileId: String) = synchronized(this) {
        preferences.edit()
            .remove("$profileId.access")
            .remove("$profileId.refresh")
            .remove("$profileId.headers")
            .apply()
    }

    private fun write(key: String, value: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val ciphertext = cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))
        val blob = ByteArray(cipher.iv.size + ciphertext.size)
        cipher.iv.copyInto(blob)
        ciphertext.copyInto(blob, cipher.iv.size)
        preferences.edit().putString(key, Base64.encodeToString(blob, Base64.NO_WRAP)).apply()
    }

    private fun read(key: String): String? {
        val encoded = preferences.getString(key, null) ?: return null
        return runCatching {
            val blob = Base64.decode(encoded, Base64.NO_WRAP)
            require(blob.size > IV_BYTES)
            val iv = blob.copyOfRange(0, IV_BYTES)
            val ciphertext = blob.copyOfRange(IV_BYTES, blob.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)
        }.getOrNull()
    }

    private fun secretKey(): SecretKey {
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER).run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }

    companion object {
        private const val PREFERENCES = "abs_secure_credentials"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "frostbooks_audiobookshelf_aes_gcm_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val PENDING_OPENID = "pending.openid"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
        private val RESERVED_HEADERS = setOf("authorization", "x-refresh-token", "x-return-tokens", "host", "cookie")
    }
}
