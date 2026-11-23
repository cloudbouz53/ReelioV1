@file:Suppress("DEPRECATION")
package com.boz.reeliov1.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** A key together with the account that owns it. The key is redacted from [toString]. */
class OwnedCredential(val uid: String, val key: String) {
    override fun toString(): String = "OwnedCredential(configured=${key.isNotBlank()})"
}

/**
 * The single AI credential, kept per authenticated account: one OpenRouter API key per Firebase uid
 * authenticates both transcription and generation. The owner is resolved on every call.
 */
interface CredentialStore {
    /** Where the owner comes from. Exposed so callers can follow account changes. */
    val owner: CredentialOwner

    /**
     * The current account's credential (key may be empty), or null when signed out or when the account
     * changed while reading. Never returns another account's key.
     */
    fun current(): OwnedCredential?

    /**
     * Saves a nonblank trimmed key for [expectedUid]; blank input leaves an existing key unchanged.
     * Throws [CredentialOwnerChangedException] unless [expectedUid] is the authenticated uid before and after.
     */
    fun setOpenRouterApiKey(key: String, expectedUid: String)
    fun clearOpenRouterApiKey(expectedUid: String)

    fun isOpenRouterConfigured(): Boolean = current()?.key?.isNotBlank() == true

    /** Whether on-device processing has the credential it needs. */
    fun isProcessingConfigured(): Boolean = isOpenRouterConfigured()
}

/** A safe error without provider secrets or underlying cryptographic exception details. */
class CredentialStorageException : IllegalStateException("Secure credential storage is unavailable")

/** The authenticated account is not the one the operation was for. The message carries no uid or key. */
class CredentialOwnerChangedException : IllegalStateException("The signed-in account changed")

class EncryptedCredentialStore internal constructor(
    override val owner: CredentialOwner,
    private val openPreferences: () -> SharedPreferences,
) : CredentialStore {
    constructor(context: Context, owner: CredentialOwner = FirebaseCredentialOwner(context)) : this(owner, {
        // An earlier build fell back to plaintext preferences; remove only that retired file.
        try { context.deleteSharedPreferences(LEGACY_PLAINTEXT_FILE_NAME) } catch (_: Exception) { }
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context, PREFS_FILE_NAME, masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    })

    // A failed initialization can be retried; it never substitutes a per-instance memory store.
    private val prefs: SharedPreferences by lazy { openPreferences().also(::removeRetiredKeys) }

    private val lock = Any()

    override fun current(): OwnedCredential? = synchronized(lock) {
        val before = owner.currentUid() ?: return null
        val key = securely { prefs.getString(slot(before), "") ?: "" }
        if (owner.currentUid() != before) return null
        OwnedCredential(before, key)
    }

    override fun setOpenRouterApiKey(key: String, expectedUid: String) {
        val clean = key.trim()
        if (clean.isEmpty()) return
        synchronized(lock) {
            requireOwner(expectedUid)
            securely {
                val name = slot(expectedUid)
                check(prefs.edit().putString(name, clean).commit())
                check(prefs.getString(name, "") == clean)
            }
            requireOwner(expectedUid)
        }
    }

    override fun clearOpenRouterApiKey(expectedUid: String) {
        synchronized(lock) {
            requireOwner(expectedUid)
            securely {
                val name = slot(expectedUid)
                check(prefs.edit().remove(name).commit())
                check(prefs.getString(name, "").isNullOrEmpty())
            }
            requireOwner(expectedUid)
        }
    }

    private fun requireOwner(expectedUid: String) {
        if (expectedUid.isBlank() || owner.currentUid() != expectedUid) throw CredentialOwnerChangedException()
    }

    private inline fun <T> securely(block: () -> T): T = try {
        block()
    } catch (changed: CredentialOwnerChangedException) {
        throw changed
    } catch (_: Exception) {
        // Never delete encrypted state or turn an unreadable credential into "not configured".
        throw CredentialStorageException()
    }

    /** Drops credentials and settings of providers that no longer exist, so no stale secret stays on the device. */
    private fun removeRetiredKeys(prefs: SharedPreferences) {
        if (RETIRED_KEYS.any(prefs::contains)) {
            check(prefs.edit().apply { RETIRED_KEYS.forEach(::remove) }.commit())
        }
    }

    companion object {
        private const val PREFS_FILE_NAME = "reelio_secure_credentials"
        private const val LEGACY_PLAINTEXT_FILE_NAME = "reelio_secure_prefs_fallback"
        private const val LEGACY_UNSCOPED_OPENROUTER = "key_openrouter_api"
        private const val SCOPED_PREFIX = "key_openrouter_api.uid."
        private fun slot(uid: String) = SCOPED_PREFIX + uid
        internal val RETIRED_KEYS = listOf(
            // Written before keys were scoped to an account. Deleted, never assigned to any uid.
            LEGACY_UNSCOPED_OPENROUTER,
            "key_groq_api", "key_elevenlabs_api",
            "key_cloudflare_account_id", "key_cloudflare_api_token", "ai_provider",
        )
    }
}

class InMemoryCredentialStore(override val owner: CredentialOwner = NoCredentialOwner) : CredentialStore {
    private val keys = mutableMapOf<String, String>()
    private val lock = Any()

    override fun current(): OwnedCredential? = synchronized(lock) {
        val before = owner.currentUid() ?: return null
        val key = keys[before].orEmpty()
        if (owner.currentUid() != before) return null
        OwnedCredential(before, key)
    }

    override fun setOpenRouterApiKey(key: String, expectedUid: String) {
        if (key.isBlank()) return
        synchronized(lock) {
            requireOwner(expectedUid)
            keys[expectedUid] = key.trim()
            requireOwner(expectedUid)
        }
    }

    override fun clearOpenRouterApiKey(expectedUid: String) {
        synchronized(lock) {
            requireOwner(expectedUid)
            keys.remove(expectedUid)
            requireOwner(expectedUid)
        }
    }

    private fun requireOwner(expectedUid: String) {
        if (expectedUid.isBlank() || owner.currentUid() != expectedUid) throw CredentialOwnerChangedException()
    }
}
