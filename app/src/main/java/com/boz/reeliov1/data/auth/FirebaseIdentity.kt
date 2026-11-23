package com.boz.reeliov1.data.auth

import android.content.Context
import com.boz.reeliov1.BuildConfig
import com.boz.reeliov1.data.local.AuthenticatedOwner
import com.boz.reeliov1.data.sync.await
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore

/**
 * A Firebase project binding. Every field is required: a half-configured build must never create a
 * cloud identity, because an unusable principal would strand local data behind it.
 */
data class FirebaseConfiguration(val projectId: String, val apiKey: String, val applicationId: String) {
    val isUsable: Boolean
        get() = projectId.isNotBlank() && apiKey.isNotBlank() && applicationId.isNotBlank()
}

/**
 * The production identity provider.
 *
 * This replaces the "no production adapter is wired yet" gap that blocked the migration: it is the
 * first [AuthenticatedOwner] backed by a real Firebase Authentication principal, and it also owns the
 * Firestore handle bound to the same [FirebaseApp] so identity and cloud data can never belong to
 * different projects.
 *
 * The app initializes Firebase programmatically (there is no google-services.json), which keeps the
 * emulator and production paths on identical code and lets an unconfigured build stay inert.
 */
object FirebaseIdentity {
    /** Named so the emulator's separate app instance can coexist inside a test process. */
    const val APP_NAME = "reelio"

    fun configuration(): FirebaseConfiguration = FirebaseConfiguration(
        projectId = BuildConfig.FIREBASE_PROJECT_ID.trim(),
        apiKey = BuildConfig.FIREBASE_API_KEY.trim(),
        applicationId = BuildConfig.FIREBASE_APPLICATION_ID.trim()
    )

    /** Returns null when no project is configured. Never throws for a missing configuration. */
    fun initialize(context: Context): FirebaseApp? {
        val configuration = configuration()
        if (!configuration.isUsable) return null
        // I2: an isolated staging build is closed until the approved run lease is valid. This is the
        // earliest "before SDK initialization" gate: a foreign/retained/expired approval means no
        // FirebaseApp lookup or creation, so no SDK network path can be reached.
        if (!com.boz.reeliov1.data.staging.ValidationCloudPolicy.permitsCloud(context)) return null
        val existing = FirebaseApp.getApps(context.applicationContext).firstOrNull { it.name == APP_NAME }
        if (existing != null) {
            // A retained named app must carry the same project/key/application id this build embeds;
            // a mismatch (e.g. a same-name app from an earlier shared-target test) is refused without
            // modifying or deleting that app, so no foreign Auth/Firestore handle is ever reused.
            val options = existing.options
            if (options.projectId != configuration.projectId ||
                options.apiKey != configuration.apiKey ||
                options.applicationId != configuration.applicationId
            ) {
                return null
            }
            return existing
        }
        return FirebaseApp.initializeApp(
            context.applicationContext,
            FirebaseOptions.Builder()
                .setProjectId(configuration.projectId)
                .setApiKey(configuration.apiKey)
                .setApplicationId(configuration.applicationId)
                .build(),
            APP_NAME
        )
    }

    fun auth(context: Context): FirebaseAuth? = initialize(context)?.let { FirebaseAuth.getInstance(it) }

    fun firestore(context: Context): FirebaseFirestore? = initialize(context)?.let { FirebaseFirestore.getInstance(it) }

    /** The synchronous adapter the local admission fence reads. Null means "no principal". */
    internal fun owner(context: Context): AuthenticatedOwner = AuthenticatedOwner { auth(context)?.currentUser?.uid }

    /**
     * Bootstraps a principal for this installation when none exists.
     *
     * Anonymous identity is the faithful successor to the legacy per-install API token: it is stable
     * across restarts and upgrades, so migrated local records stay owned by the same person. It is NOT
     * multi-device identity — linking a real sign-in method is a separate, explicit operation.
     *
     * Returns null when Firebase is not configured, so callers can fail closed to the existing storage.
     */
    suspend fun ensureSignedIn(context: Context, localRecordsExist: () -> Boolean): String? {
        val auth = auth(context) ?: return null
        auth.currentUser?.let { return it.uid }
        // Never mint a cloud identity for an installation that already has local records and no
        // configured provider: those records would be orphaned behind an anonymous account.
        if (localRecordsExist()) return null
        return auth.signInAnonymously().await().user?.uid
    }

    /**
     * Account switching: the caller MUST fence local commit boundaries and cancel in-flight work
     * before this runs, then re-admit on the new principal. Fencing first is what prevents a write
     * buffered for the old owner from landing under the new one.
     */
    suspend fun signOut(context: Context, fence: suspend () -> Unit) {
        fence()
        auth(context)?.signOut()
    }
}
