package com.boz.reeliov1.data.staging

import android.content.Context
import com.boz.reeliov1.BuildConfig
import java.io.File

/**
 * Debug validation-cloud admission policy (I2).
 *
 * Closed by default in a **live** isolated build: no FirebaseApp is created, no coordinator installed, no
 * Worker transfer attempted until [isRunAdmitted] returns true —
 * which requires an approved, non-expired [ApprovedRun] whose target hash and run id match the values
 * baked into this artifact.
 *
 * "Live" means `REELIO_STAGING_ISOLATED && !HERMETIC_VALIDATION`: the hermetic/emulator validation build
 * shares the isolated flag (both pass `REELIO_ISOLATED_VALIDATION=true`) but is local-only, so its
 * loopback Worker/backend paths must keep working unchanged. That distinction — not the isolated flag
 * alone — is what separates a real staging run from an emulator fixture.
 */
object ValidationCloudPolicy {

    private const val APPROVED_RUN_FILE = "phase-i-approved-run.json"

    /** The bootstrap admission gate. Closed until [completeAuthBootstrap] confirms a matching uid. */
    private val lock = Any()
    private var bootstrapExpectedUid: String? = null
    private var bootstrapVerifiedUid: String? = null
    private var bootstrapAborted: Boolean = false

    @Volatile
    private var cachedRun: ApprovedRun? = null

    fun approvedFile(context: Context): File = File(context.noBackupFilesDir, APPROVED_RUN_FILE)

    /** True only for the live isolated build: the isolated flag, not the hermetic/emulator tessellation. */
    fun isLiveStaging(): Boolean = BuildConfig.REELIO_STAGING_ISOLATED && !BuildConfig.HERMETIC_VALIDATION

    /**
     * Loads and parses the approved-run lease. Returns null for a missing, unparsable or structurally
     * malformed file — the "no approval" state the startup fence refuses.
     */
    fun loadApprovedRun(context: Context): ApprovedRun? {
        val run = runCatching { approvedFile(context).readText() }.getOrNull()?.let(ApprovedRun::parse)
        cachedRun = run
        return run
    }

    /**
     * True when the restored principal is admissible.
     *
     * The synthetic-owner restriction applies ONLY to a live isolated staging run. An ordinary debug
     * build (hermetic, emulator or production-configured) admits a real account normally; applying the
     * lease check there refused every legitimate session.
     */
    fun verifyRestoredPrincipal(uid: String): Boolean =
        !isLiveStaging() || (cachedRun?.admitsUid(uid) ?: false)

    /** The admission gate for the real cloud path. The hermetic/emulator and ordinary builds pass through. */
    fun permitsCloud(context: Context): Boolean =
        !isLiveStaging() || isRunAdmitted(context)

    /**
     * Staging admission is closed until a run that is *this* build, *this* run and *now*. A missing,
     * blank, foreign or expired lease leaves the coordinator uninstalled and the SDK uninitialised.
     * The baked facts must be present too: a live build with a blank run id or target hash is refused
     * rather than treated as "no lease to check".
     */
    fun isRunAdmitted(context: Context): Boolean {
        if (!isLiveStaging()) return true
        if (BuildConfig.REELIO_STAGING_TARGET_HASH.isEmpty()) return false
        if (BuildConfig.REELIO_STAGING_RUN_ID.isEmpty()) return false
        val run = loadApprovedRun(context) ?: return false
        if (!run.validAt(System.currentTimeMillis())) return false
        if (run.targetHash != BuildConfig.REELIO_STAGING_TARGET_HASH) return false
        if (run.runId != BuildConfig.REELIO_STAGING_RUN_ID) return false
        return true
    }

    // ---- authentication bootstrap gate (I3, used by PhaseIStagingAuthBootstrap) -----------------

    fun beginAuthBootstrap(expectedUid: String) = synchronized(lock) {
        bootstrapExpectedUid = expectedUid
        bootstrapVerifiedUid = null
        bootstrapAborted = false
    }

    fun completeAuthBootstrap(verifiedUid: String) = synchronized(lock) {
        if (!bootstrapAborted && verifiedUid == bootstrapExpectedUid) {
            bootstrapVerifiedUid = verifiedUid
        }
    }

    fun abortAuthBootstrap() = synchronized(lock) {
        bootstrapAborted = true
        bootstrapVerifiedUid = null
    }

    /** True only after a matching uid was verified and nothing aborted the bootstrap. */
    fun isBootstrapAdmitted(uid: String): Boolean = synchronized(lock) {
        !bootstrapAborted && bootstrapVerifiedUid != null && bootstrapVerifiedUid == uid && bootstrapExpectedUid == uid
    }
}