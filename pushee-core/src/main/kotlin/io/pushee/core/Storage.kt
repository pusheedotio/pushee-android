package io.pushee.core

/** A storage read or write failed (not "the value is absent", which is `null`). */
public class StorageException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Encrypted key-value storage for the device secret, ids, identity and the queue. On Android it is
 * backed by an AndroidKeyStore key and excluded from backups (contract, Storage rule 5).
 */
public interface SecureStore {
    /** The value, or `null` when absent. Throws [StorageException] when it cannot be read. */
    @Throws(StorageException::class)
    public fun get(key: String): String?

    /** Writes synchronously (on disk when it returns). Throws [StorageException] on failure. */
    @Throws(StorageException::class)
    public fun set(key: String, value: String)

    @Throws(StorageException::class)
    public fun delete(key: String)
}

/** For tests and for apps that bring their own storage. */
public class InMemoryStore : SecureStore {
    public val items: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()
    override fun get(key: String): String? = items[key]
    override fun set(key: String, value: String) {
        items[key] = value
    }

    override fun delete(key: String) {
        items.remove(key)
    }
}

public object StoreKeys {
    public const val DEVICE_SECRET: String = "pushee_device_secret"
    public const val DEVICE_ID: String = "pushee_device_id"
    public const val SUBSCRIBER_ID: String = "pushee_subscriber_id"
    public const val EXTERNAL_ID: String = "pushee_external_id"
    public const val IDENTITY_HASH: String = "pushee_identity_hash"
    public const val BLOCKED_UNTIL: String = "pushee_registration_blocked_until"

    /** JSON `{id, at}`: the last notification the user opened, for custom event attribution. */
    public const val LAST_OPENED: String = "pushee_last_opened_notification"

    /** JSON list of queued calls (identity, tags, events), so they survive the app being killed. */
    public const val OUTBOX: String = "pushee_outbox"

    /** Local only, never sent: `true` / `false` (see `consentRequired`). */
    public const val CONSENT_GIVEN: String = "pushee_consent_given"

    /** Local only: the in-app opt-out of `setPushEnabled` (`false` when opted out). */
    public const val PUSH_ENABLED: String = "pushee_push_enabled"
}

public class DeviceCredentials(public val deviceSecret: String, public val deviceId: String)

public object Credentials {
    private const val BASE64URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    public fun base64url(bytes: ByteArray): String {
        val out = StringBuilder()
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xff
            val b1 = if (i + 1 < bytes.size) bytes[i + 1].toInt() and 0xff else 0
            val b2 = if (i + 2 < bytes.size) bytes[i + 2].toInt() and 0xff else 0
            val n = (b0 shl 16) or (b1 shl 8) or b2
            out.append(BASE64URL[(n shr 18) and 63]).append(BASE64URL[(n shr 12) and 63])
            if (i + 1 < bytes.size) out.append(BASE64URL[(n shr 6) and 63])
            if (i + 2 < bytes.size) out.append(BASE64URL[n and 63])
            i += 3
        }
        return out.toString()
    }

    /** 32 CSPRNG bytes as base64url: 43 characters from `[A-Za-z0-9_-]` (contract rule 1). */
    public fun generateSecret(randomBytes: (Int) -> ByteArray): String {
        while (true) {
            val secret = base64url(randomBytes(32))
            // The server rejects secrets with fewer than 8 different characters; 32 random bytes
            // practically never hit that, but never send something the server would refuse.
            if (Validation.isDeviceSecret(secret)) return secret
        }
    }

    /**
     * Loads the device secret and device id, creating them on first launch. New values are written
     * and read back BEFORE the caller may register (contract rule 2): a secret that only exists in
     * memory would be lost when the app is killed, and the server would hold a hash nobody can match.
     *
     * A storage READ error is never treated as "no secret": regenerating the secret for a token the
     * server already knows locks the device out (rule 3). The caller skips registration this launch.
     */
    public fun loadOrCreate(store: SecureStore, randomBytes: (Int) -> ByteArray, randomUUID: () -> String): DeviceCredentials {
        var secret: String?
        var deviceId: String?
        try {
            secret = store.get(StoreKeys.DEVICE_SECRET)
            deviceId = store.get(StoreKeys.DEVICE_ID)
        } catch (e: StorageException) {
            throw PusheeException(PusheeErrorCode.STORAGE_FAILED, "Secure storage could not be read; registration is skipped until the next launch.")
        }
        try {
            if (!Validation.isDeviceSecret(secret)) {
                val fresh = generateSecret(randomBytes)
                store.set(StoreKeys.DEVICE_SECRET, fresh)
                secret = store.get(StoreKeys.DEVICE_SECRET)
                if (secret != fresh) throw StorageException("read-back mismatch")
            }
            if (!Validation.isDeviceId(deviceId)) {
                val freshId = randomUUID()
                store.set(StoreKeys.DEVICE_ID, freshId)
                deviceId = store.get(StoreKeys.DEVICE_ID)
                if (deviceId != freshId) throw StorageException("read-back mismatch")
            }
        } catch (e: StorageException) {
            throw PusheeException(PusheeErrorCode.STORAGE_FAILED, "The device secret could not be stored; registration is skipped until the next launch.")
        }
        return DeviceCredentials(secret!!, deviceId!!)
    }
}
