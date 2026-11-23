package com.boz.reeliov1.data.management

import org.json.JSONObject

/**
 * What the portable projection knows about the Room v7/v8 recovery tables — which is: nothing it exports.
 *
 * v7 added `recovery_component`, `recovery_manifest` and `recovery_conflict` (the Issue A recovery
 * foundation, `data/local/ReelioDatabase.kt` `MIGRATION_6_7`). [PortableRoomProjection] serializes
 * library rows, aliases, tombstones, conflict *headers*, sync bases/drafts and completion evidence.
 * It reads none of those three tables, and it must not start pretending otherwise:
 *
 *  * `recovery_conflict.localSnapshot` is the user's own unsaved edit — the one thing Issue A exists to
 *    keep. A document that listed `conflicts` (headers only, from the old `conflict` table) and stayed
 *    silent about recovery rows would read like a complete backup of a state that is not in it.
 *  * `recovery_manifest.mappingState == "UNKNOWN"` means an operation whose cloud identity was never
 *    proven. Exporting it as if it were restorable would be a claim this projection cannot support,
 *    because restore has no way to re-derive the mapping (that is exactly the M5/M6 work the design doc
 *    defers).
 *  * `recovery_component` rows with `ackedGeneration IS NULL` are owed work, and an export cannot mark
 *    them as settled.
 *
 * So the coverage statement is emitted instead: counts, `exported=false`, and the reasons that make the
 * document a **debug export**, not a backup and not a recovery format.
 */
internal object PortableRecoveryCoverage {

    /** The one portable format this object can ever describe: an export, never a restore source. */
    const val EXPORTED = false

    /** Stable, greppable reason. It is a fact about the projection, not about the user's data. */
    const val REASON = "RECOVERY_STATE_NOT_PORTABLE"

    /**
     * @param components recovery rows with local generations the cloud has not acknowledged.
     * @param manifests in-flight operation manifests, including every `UNKNOWN` mapping.
     * @param conflicts **unresolved** `recovery_conflict` rows — the ones holding the user's unsaved
     *   `localSnapshot`. Resolved rows are excluded on purpose: they are finished work, and counting them
     *   would make every document from a device that ever had a conflict unrestoreable.
     * @param reviews v8 `recovery_review` rows: the frozen source bytes the user reviewed. Never
     *   serialized, and never safe to import past: the export cannot carry the reviewed content.
     * @param actions v8 `recovery_action` rows: the reserved copy identities. Losing them would make a
     *   retried Save-as-New allocate a second copy, so they are a restore blocker too.
     */
    data class Coverage(
        val components: Int,
        val manifests: Int,
        val conflicts: Int,
        val reviews: Int = 0,
        val actions: Int = 0
    ) {
        init {
            require(components >= 0 && manifests >= 0 && conflicts >= 0 && reviews >= 0 && actions >= 0) { "NEGATIVE_RECOVERY_COUNT" }
        }

        /** Recovery state that exists on this device and is absent from the portable document. */
        val pending: Int get() = components + manifests + conflicts + reviews + actions

        /** True only when there was nothing to leave behind — otherwise the document is not a backup. */
        val claimsCompletenessSafely: Boolean get() = pending == 0

        /**
         * Whether a `recovery_conflict` snapshot could be recovered from this document. It never can:
         * the rows are not serialized, so no count and no flag turns the export into a recovery format.
         */
        val recoverableFromProjection: Boolean get() = false

        fun toJson(): JSONObject = JSONObject()
            .put("components", components)
            .put("manifests", manifests)
            .put("conflicts", conflicts)
            .put("reviews", reviews)
            .put("actions", actions)
            .put("pending", pending)
            .put("exported", EXPORTED)
            .put("recoverableFromProjection", recoverableFromProjection)
            .put("completeBackup", claimsCompletenessSafely)
            .put("reason", if (pending == 0) "NO_RECOVERY_STATE" else REASON)
    }

    fun of(components: Int, manifests: Int, conflicts: Int, reviews: Int = 0, actions: Int = 0): Coverage =
        Coverage(components, manifests, conflicts, reviews, actions)

    /** The portable document's coverage key. Absent means written before this block existed. */
    const val KEY = "recoveryCoverage"

    /** A document that both claims to export recovery state and is not serialized — self-contradictory. */
    const val CONTRADICTION = "PORTABLE_RECOVERY_COVERAGE_CONTRADICTION"

    /**
     * Refuses a portable document as a **restore source** when it declares unexported recovery
     * conflicts. Those rows hold the user's own unsaved edit — the one record Issue A exists to preserve —
     * and committing such a document would report a successful import while dropping it.
     *
     * Owed generations (`components`) and unresolved operations (`manifests`) are deliberately *not*
     * blockers: they are sync state the cloud still holds, and refusing every import that had any would
     * make the debug import path unusable in exactly the staging builds it is for, without protecting a
     * byte of user data.
     *
     * A coverage block that is present but malformed is refused, not treated as empty: absence of the
     * block means "written before this existed", which is a different fact. Absent therefore stays
     * importable, so no snapshot already in a private archive directory becomes unimportable.
     */
    fun verifyRestoreSource(data: JSONObject) {
        val coverage = data.optJSONObject(KEY) ?: return
        // A block that exists but carries no numbers is not an empty recovery state — it is a document
        // whose author did not finish the statement. Refuse it instead of reading absence as "nothing owed".
        require(coverage.has("conflicts")) { CONTRADICTION }
        check(!coverage.optBoolean("exported")) { CONTRADICTION }
        check(!coverage.optBoolean("recoverableFromProjection")) { CONTRADICTION }
        check(coverage.getInt("conflicts") >= 0) { CONTRADICTION }
        // v8 review/action keys are absent only in documents written by a pre-v8 build, which by
        // construction had no such tables — zero is then the factual value, not a guess.
        val reviews = coverage.optInt("reviews", 0)
        val actions = coverage.optInt("actions", 0)
        check(reviews >= 0 && actions >= 0) { CONTRADICTION }
        check(coverage.getInt("conflicts") == 0 && reviews == 0 && actions == 0) { REASON }
    }
}
