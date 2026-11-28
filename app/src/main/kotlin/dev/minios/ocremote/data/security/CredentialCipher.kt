package dev.minios.ocremote.data.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Encrypts server credentials before they are written to DataStore.
 *
 * The AES key lives in the Android Keystore and never leaves it. Ciphertext is
 * stored as `enc1:<iv>:<ciphertext>` so existing plaintext values keep working
 * and are migrated the next time the server list is written.
 */
@Singleton
class CredentialCipher @Inject constructor() {
    companion object {
        private const val TAG = "CredentialCipher"
        private const val PREFIX = "enc1:"
        private const val KEY_ALIAS = "oc_remote_credentials_v1"
        private const val KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
    }

    fun encrypt(value: String?): String? {
        if (value.isNullOrEmpty() || value.startsWith(PREFIX)) return value
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val ciphertext = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            PREFIX +
                Base64.encodeToString(cipher.iv, Base64.NO_WRAP) +
                ":" +
                Base64.encodeToString(ciphertext, Base64.NO_WRAP)
        }.getOrElse {
            // Do not break saving a server if the keystore is temporarily
            // unavailable; fall back to plaintext and surface the problem in
            // the diagnostic log.
            Log.e(TAG, "Unable to encrypt credential", it)
            value
        }
    }

    fun decrypt(value: String?): String? {
        if (value.isNullOrEmpty() || !value.startsWith(PREFIX)) return value
        return runCatching {
            val payload = value.removePrefix(PREFIX)
            val separator = payload.indexOf(':')
            require(separator > 0) { "Malformed encrypted credential" }
            val iv = Base64.decode(payload.substring(0, separator), Base64.NO_WRAP)
            val ciphertext = Base64.decode(payload.substring(separator + 1), Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        }.getOrElse {
            // A restored backup can invalidate the keystore key. Treat the
            // credential as missing so the user can re-enter it.
            Log.e(TAG, "Unable to decrypt credential", it)
            null
        }
    }

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }
}
