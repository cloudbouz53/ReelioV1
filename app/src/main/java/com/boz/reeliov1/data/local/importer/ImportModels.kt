package com.boz.reeliov1.data.local.importer

import com.boz.reeliov1.data.library.LocalLibrarySnapshot
import com.boz.reeliov1.data.local.AliasInput
import com.boz.reeliov1.data.local.CategoryEntity
import com.boz.reeliov1.data.local.MembershipEntity
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.ReelEntity

/** Why a source record or relationship blocks the import. Carries locations and codes only, never record content. */
enum class IssueCode {
    MALFORMED_RECORD, DUPLICATE_CATEGORY_ID, DUPLICATE_REEL_ID, DUPLICATE_NOTE_ID,
    MEMBERSHIP_UNKNOWN_CATEGORY, MEMBERSHIP_UNKNOWN_REEL, MALFORMED_MEMBERSHIP
}
data class SourceIssue(val code: IssueCode, val location: String, val detail: String = "")

/** Parsed (but not yet trusted) legacy content. [issues] non-empty means the import must not start. */
data class ParsedLegacy(val snapshot: LocalLibrarySnapshot, val issues: List<SourceIssue>)

enum class SourceFailure { NOT_FOUND, UNREADABLE, MALFORMED_SOURCE, UNSUPPORTED_VERSION, UNAVAILABLE }

sealed interface SourceLoad {
    data class Loaded(val parsed: ParsedLegacy) : SourceLoad
    data class Failed(val code: SourceFailure, val retryable: Boolean = false) : SourceLoad
}

interface LegacySource {
    /** Stable label for reports ("snapshot-file", "export-zip", "paged-http"). */
    val label: String
    /** Read-only. Must never modify legacy storage. */
    suspend fun load(): SourceLoad
}

class ImportAlias(val reelId: String, val input: AliasInput)

/** One transactional unit of [com.boz.reeliov1.data.local.LocalWriteStore.importBatch]. */
class ImportBatch(
    val categories: List<CategoryEntity> = emptyList(),
    val reels: List<ReelEntity> = emptyList(),
    val notes: List<NoteEntity> = emptyList(),
    val memberships: List<MembershipEntity> = emptyList(),
    val aliases: List<ImportAlias> = emptyList()
)

/** Written in the SAME transaction as the batch, so a checkpoint never claims more than was committed. */
class ImportProgress(val state: String, val checkpoint: String)

object ImportStates {
    const val IN_PROGRESS = "IMPORT_IN_PROGRESS"
    const val COMPLETED = "IMPORT_COMPLETED"
    const val VERIFY_FAILED = "IMPORT_VERIFY_FAILED"
}

data class ImportCounts(
    val inserted: Int = 0,
    /** Same id already present from a previous import: untouched (idempotent no-op). */
    val alreadyPresent: Int = 0,
    /** Existing local row (user data) preserved; the imported version was NOT applied. */
    val keptLocal: Int = 0,
    /** Room tombstone present: import skipped (no resurrection). */
    val tombstoneSkipped: Int = 0,
    /** Dependent row (note/membership/alias) skipped because its parent was not imported. */
    val parentSkipped: Int = 0
) {
    operator fun plus(o: ImportCounts) = ImportCounts(inserted + o.inserted, alreadyPresent + o.alreadyPresent,
        keptLocal + o.keptLocal, tombstoneSkipped + o.tombstoneSkipped, parentSkipped + o.parentSkipped)
}

data class ImportBatchResult(
    val categories: ImportCounts = ImportCounts(),
    val reels: ImportCounts = ImportCounts(),
    val notes: ImportCounts = ImportCounts(),
    val memberships: ImportCounts = ImportCounts(),
    val aliases: ImportCounts = ImportCounts(),
    val conflictsRecorded: Int = 0
) {
    operator fun plus(o: ImportBatchResult) = ImportBatchResult(categories + o.categories, reels + o.reels,
        notes + o.notes, memberships + o.memberships, aliases + o.aliases, conflictsRecorded + o.conflictsRecorded)
}

data class VerificationReport(
    val missingIds: List<String>,
    val mismatchedIds: List<String>,
    val sourceCategories: Int, val sourceReels: Int, val sourceNotes: Int, val sourceMemberships: Int,
    val membershipChecksumSource: String, val membershipChecksumRoom: String
) {
    val passed get() = missingIds.isEmpty() && mismatchedIds.isEmpty() && membershipChecksumSource == membershipChecksumRoom
}

data class ImportReport(
    val source: String,
    val fingerprint: String,
    val resumedFromCheckpoint: Boolean,
    val totals: ImportBatchResult,
    val batchesCommitted: Int,
    val verification: VerificationReport,
    val backupDir: String
)

sealed interface ImportOutcome {
    data class Completed(val report: ImportReport) : ImportOutcome
    /** Source parsed but contains malformed/ambiguous records: nothing was written (plan: halt & ask). */
    data class Blocked(val issues: List<SourceIssue>) : ImportOutcome
    data class SourceFailed(val code: SourceFailure, val retryable: Boolean) : ImportOutcome
    /** Empty source is never treated as "nothing to import = success" nor as permission to erase anything. */
    data object EmptySource : ImportOutcome
    data class BackupFailed(val code: String) : ImportOutcome
    /** Failure mid-import. Committed batches + checkpoint remain; state is IN_PROGRESS; re-run resumes. */
    data class Interrupted(val code: String, val committedBatches: Int) : ImportOutcome
    data class VerificationFailed(val report: ImportReport) : ImportOutcome
}
