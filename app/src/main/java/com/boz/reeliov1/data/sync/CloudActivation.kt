package com.boz.reeliov1.data.sync

/**
 * Why the cloud/Room data path is in its current state, as a value the UI and the repository provider
 * can both reason about. This is the "explicit readiness and migration gate" that the migration was
 * missing: previously nothing decided *whether* a cloud session could be started, so nothing could
 * refuse one.
 */
sealed interface CloudActivation {
    /** No Firebase project is bound to this build. The app is local-only; no cloud call is made. */
    data object NotConfigured : CloudActivation

    /** Cloud is available and this device holds nothing to protect: sign-in can be offered freely. */
    data object SignInRequired : CloudActivation

    /**
     * This device holds local records and there is no authenticated account.
     *
     * The only safe action is to ask the user to sign in or create an account. Silently minting a new
     * anonymous identity here would attach the existing library to a principal the user cannot
     * recover on another device — and, worse, would make the data look "already owned" so the
     * migration would never run.
     */
    data class LocalDataWithoutAccount(val records: Int) : CloudActivation

    /** Signed in, and existing local records still have to be carried into the new schema. */
    data class MigrationRequired(val uid: String, val records: Int) : CloudActivation

    /** Signed in and migrated: the sync engine may run for [uid]. */
    data class Ready(val uid: String) : CloudActivation

    /** True only when the Room-backed cloud path may be selected at all. */
    val allowsRoom: Boolean get() = this is Ready

    /** True when the app must not attempt any network call to Firebase. */
    val isOfflineOnly: Boolean get() = this is NotConfigured
}

/**
 * The pure decision function behind [CloudActivation].
 *
 * Kept free of Android and Firebase types so every branch is unit-testable without an emulator, and
 * so the same logic can be asserted in a rules test and in a JVM test without divergence.
 */
object CloudActivationGate {

    /**
     * @param firebaseConfigured every required Firebase field is present and non-blank.
     * @param signedInUid the currently authenticated uid, or null when signed out.
     * @param localRecordCount records this device holds that a migration would have to carry over.
     * @param migrationCompleted the durable migration checkpoint says this user was already migrated.
     */
    fun decide(
        firebaseConfigured: Boolean,
        signedInUid: String?,
        localRecordCount: Int,
        migrationCompleted: Boolean
    ): CloudActivation {
        require(localRecordCount >= 0) { "INVALID_RECORD_COUNT" }
        if (!firebaseConfigured) return CloudActivation.NotConfigured
        val records = localRecordCount
        val uid = signedInUid?.takeIf { it.isNotBlank() }
            ?: return if (records > 0) {
                CloudActivation.LocalDataWithoutAccount(records)
            } else {
                CloudActivation.SignInRequired
            }
        // Migration matters only when there is something local to carry across. A fresh install on a
        // second device pulls from the cloud instead, so it is Ready immediately.
        if (!migrationCompleted && records > 0) return CloudActivation.MigrationRequired(uid, records)
        return CloudActivation.Ready(uid)
    }
}
