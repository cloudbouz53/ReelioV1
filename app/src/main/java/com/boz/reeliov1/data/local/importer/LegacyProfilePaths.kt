package com.boz.reeliov1.data.local.importer

import android.app.Application
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.io.File
import java.security.MessageDigest

/**
 * Locates a profile-scoped legacy file without ever relocating or rewriting it.
 *
 * The profile id is the SHA-256 of the backend URL stored by the retired connection screen. If that
 * encrypted preference is unreadable on a particular launch, the id would resolve to the empty-URL hash
 * and a migration would silently see "no data". A single existing candidate under
 * `files/backends/<profileId>/` is therefore accepted as the read-only source. Ambiguity (more than one
 * candidate) deliberately returns the current profile path: guessing between two libraries could attach
 * the wrong one.
 */
object LegacyProfilePaths {
    fun file(application: Application, relative: String): File =
        resolve(application.filesDir, relative, storedBackendUrl(application))

    internal fun resolve(filesDir: File, relative: String, storedUrl: String): File {
        val current = File(filesDir, "backends/${legacyProfileId(storedUrl)}/$relative")
        if (current.exists()) return current
        val candidates = File(filesDir, "backends").listFiles { entry -> entry.isDirectory }
            .orEmpty()
            .map { File(it, relative) }
            .filter { it.exists() }
        return candidates.singleOrNull() ?: current
    }

    /** Same hash the retired `BackendProfile.storageId` produced, so existing profile folders are still found. */
    internal fun legacyProfileId(url: String): String = MessageDigest.getInstance("SHA-256")
        .digest(url.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    /** Read-only. A missing or unreadable preference yields the empty URL, never an exception. */
    private fun storedBackendUrl(application: Application): String = runCatching {
        @Suppress("DEPRECATION")
        EncryptedSharedPreferences.create(application, "reelio_backend_connection",
            MasterKey.Builder(application).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
            .getString("url", "").orEmpty()
    }.getOrDefault("")
}
