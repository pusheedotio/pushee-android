package io.pushee.android

import android.annotation.SuppressLint
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import io.pushee.core.SecureStore
import io.pushee.core.StorageException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Keystore-backed storage for the device secret, ids, identity and the queue (contract, Storage).
 *
 * Values are encrypted with AES-256-GCM under a non-exportable AndroidKeyStore key (the key name
 * is bound in as associated data) and kept in the SharedPreferences file `pushee_secure`. This is
 * what androidx EncryptedSharedPreferences did, without the deprecated security-crypto library.
 *
 * The Keystore key is never part of a backup, so a copy of the file restored on another phone
 * cannot be decrypted: it reads as absent and that phone registers as a new device. Apps should
 * still exclude the file from Auto Backup (`@xml/pushee_data_extraction_rules`).
 *
 * A value that can never be decrypted again (wrong key, missing key) is deleted and reads as
 * absent; a Keystore that is temporarily unusable throws [StorageException], and the engine then
 * skips registration instead of generating a new secret (contract rule 3).
 */
// commit(), not apply(): a write must be on disk before the request that depends on it is sent.
@SuppressLint("ApplySharedPref")
internal class KeystoreStore(context: Context) : SecureStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    override fun get(key: String): String? {
        val stored = prefs.getString(key, null) ?: return null
        val parts = stored.split(":")
        val key0 = try {
            existingKey()
        } catch (e: Exception) {
            throw StorageException("Keystore unavailable", e)
        }
        if (key0 == null || parts.size != 2) return forget(key)
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key0, GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            cipher.updateAAD(key.toByteArray(Charsets.UTF_8))
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: AEADBadTagException) {
            forget(key)
        } catch (e: KeyPermanentlyInvalidatedException) {
            forget(key)
        } catch (e: UnrecoverableKeyException) {
            forget(key)
        } catch (e: IllegalArgumentException) {
            forget(key) // not base64: written by something else
        } catch (e: Exception) {
            throw StorageException("Keystore decryption failed", e)
        }
    }

    @Synchronized
    override fun set(key: String, value: String) {
        val encoded = try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, existingKey() ?: createKey())
            cipher.updateAAD(key.toByteArray(Charsets.UTF_8))
            val sealed = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(sealed, Base64.NO_WRAP)
        } catch (e: Exception) {
            throw StorageException("Keystore encryption failed", e)
        }
        // commit(): the value is on disk before the first registration is sent (contract rule 2).
        if (!prefs.edit().putString(key, encoded).commit()) throw StorageException("Could not write $PREFS")
    }

    @Synchronized
    override fun delete(key: String) {
        if (!prefs.edit().remove(key).commit()) throw StorageException("Could not write $PREFS")
    }

    private fun forget(key: String): String? {
        prefs.edit().remove(key).commit()
        return null
    }

    private fun existingKey(): SecretKey? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
    }

    private fun createKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    companion object {
        const val PREFS = "pushee_secure"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "io.pushee.secure.v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
