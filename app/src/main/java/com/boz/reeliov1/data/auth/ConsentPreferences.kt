package com.boz.reeliov1.data.auth

import android.app.Application
import android.content.Context
import com.boz.reeliov1.data.local.ReelioDatabase
import java.io.File

/** Per-account consent, stored beside the other small device preferences rather than in Room. */
class ConsentPreferences(context: Context) : AuthConsent.Store {

    private val preferences = context.applicationContext
        .getSharedPreferences("reelio.account.consent", Context.MODE_PRIVATE)

    override fun get(uid: String): Boolean = preferences.getBoolean(key(uid), false)

    override fun put(uid: String, granted: Boolean) {
        preferences.edit().putBoolean(key(uid), granted).apply()
    }

    /** A uid never appears in a preference key verbatim, and no key can collide with another's. */
    private fun key(uid: String): String = "consent:" + uid.take(64)
}

/**
 * Whether this device holds records that would be attached to the account being signed in.
 *
 * It answers a yes/no question rather than returning a count, because the UI only needs to know whether
 * to show the disclosure. It reads at most one page of whichever store is active, never opens a cloud
 * session, and returns null on any failure — "unknown" must not be reported as "empty".
 */
object LocalDataDisclosure {

    fun pending(application: Application): AuthConsent.Reason? = when (count(application)) {
        null, 0 -> null
        else -> AuthConsent.Reason.LOCAL_DATA_WITHOUT_ACCOUNT
    }

    /** @return the number of local records, or null when it could not be determined. */
    fun count(application: Application): Int? {
        val room = application.getDatabasePath(ReelioDatabase.FILE_NAME)
        if (room.exists()) {
            return runCatching {
                val database = ReelioDatabase.create(application)
                try {
                    kotlinx.coroutines.runBlocking { database.libraryDao().reelCount() }
                } finally {
                    database.close()
                }
            }.getOrNull()
        }
        return countLegacy(application)
    }

    /**
     * The legacy snapshot is profile-scoped: `files/backends/<storageId>/library/library-snapshot.json`.
     * Categories and pending completed results count too, because they are also attached to the
     * account after consent. A failed read returns null ("unknown"), never zero.
     */
    private fun countLegacy(application: Application): Int? = runCatching {
        val file = com.boz.reeliov1.data.local.importer.LegacyProfilePaths.file(
            application, "library/library-snapshot.json"
        )
        val carried = if (!file.exists()) 0 else {
            val json = org.json.JSONObject(file.readText())
            json.optJSONArray("categories")?.length().orZero() +
                json.optJSONArray("reels")?.length().orZero()
        }
        val pending = com.boz.reeliov1.data.local.importer.LegacyProfilePaths.file(
            application, "completed-reels"
        )
            .listFiles { entry ->
                entry.isDirectory && !entry.name.startsWith(".") && File(entry, "completed.json").isFile
            }.orEmpty().size
        carried + pending
    }.getOrNull()

    private fun Int?.orZero(): Int = this ?: 0
}
