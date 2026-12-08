package fr.local.convertisseuraudio

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts user-supplied cloud API keys (Gemini / Groq) using Android Keystore AES-GCM.
 * Stored separately from settings backups and never written to plain-text exports.
 */
internal object CloudKeys {
    private const val PREFS_NAME = "cloud_keys_secure"
    private const val KEY_ALIAS = "convertisseur_cloud_api_aes"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    const val PROVIDER_GEMINI = "gemini"
    const val PROVIDER_GROQ = "groq"

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun save(context: Context, provider: String, apiKey: String) {
        val cleaned = apiKey.trim()
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (cleaned.isEmpty()) {
            prefs.edit().remove("enc_$provider").apply()
            return
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(cleaned.toByteArray(Charsets.UTF_8))
        val payload = Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        prefs.edit().putString("enc_$provider", payload).apply()
    }

    fun get(context: Context, provider: String): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString("enc_$provider", null) ?: return ""
        val parts = raw.split(':')
        if (parts.size != 2) return ""
        return runCatching {
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val data = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(data), Charsets.UTF_8)
        }.getOrDefault("")
    }

    fun hasKey(context: Context, provider: String): Boolean = get(context, provider).isNotBlank()

    fun masked(context: Context, provider: String): String {
        val k = get(context, provider)
        if (k.isBlank()) return "Non configurée"
        return if (k.length <= 8) "••••" else "${k.take(4)}••••${k.takeLast(4)}"
    }

    fun sanitizeError(message: String?, key: String): String {
        var text = message ?: "Erreur réseau"
        if (key.isNotBlank()) text = text.replace(key, "••••")
        text = text.replace(Regex("key=[^&\\s]+"), "key=••••")
        return text
    }
}
