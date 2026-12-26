package com.phoneagent.app.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@Serializable
data class PairedPcRecord(
    val deviceId: String,
    val pcName: String,
    val wsUrl: String,
    val sessionKeyBase64: String,
    val fingerprint: String,
    val pairedAtMs: Long = System.currentTimeMillis()
)

/**
 * Stores paired PC E2EE session keys encrypted at rest using hardware-backed AndroidKeyStore AES-256-GCM.
 */
class EncryptedBridgeVault(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    fun getOrCreateDeviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = "android-" + UUID.randomUUID().toString().take(12)
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    fun savePairedPc(record: PairedPcRecord) {
        val serialized = json.encodeToString(PairedPcRecord.serializer(), record)
        val masterKey = getOrCreateMasterKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, masterKey)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(serialized.toByteArray(StandardCharsets.UTF_8))

        prefs.edit()
            .putString(KEY_VAULT_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
            .putString(KEY_VAULT_CT, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
            .apply()
    }

    fun loadPairedPc(): PairedPcRecord? {
        val ivB64 = prefs.getString(KEY_VAULT_IV, null) ?: return null
        val ctB64 = prefs.getString(KEY_VAULT_CT, null) ?: return null
        return try {
            val masterKey = getOrCreateMasterKey()
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val ct = Base64.decode(ctB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(128, iv))
            val plaintext = String(cipher.doFinal(ct), StandardCharsets.UTF_8)
            json.decodeFromString(PairedPcRecord.serializer(), plaintext)
        } catch (_: Exception) {
            null
        }
    }

    fun clearPairedPc() {
        prefs.edit()
            .remove(KEY_VAULT_IV)
            .remove(KEY_VAULT_CT)
            .apply()
    }

    private fun getOrCreateMasterKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(MASTER_KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            MASTER_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val MASTER_KEY_ALIAS = "phoneagent_e2ee_vault_master_v1"
        private const val PREFS_NAME = "phone_agent_e2ee_vault"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_VAULT_IV = "vault_iv"
        private const val KEY_VAULT_CT = "vault_ct"
    }
}
