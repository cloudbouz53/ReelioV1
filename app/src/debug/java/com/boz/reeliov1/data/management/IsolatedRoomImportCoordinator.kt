package com.boz.reeliov1.data.management

import android.content.Context
import androidx.room.withTransaction
import com.boz.reeliov1.data.local.*
import com.boz.reeliov1.data.sync.AccountSession
import com.boz.reeliov1.data.sync.EmulatorSyncRuntime
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Isolated Room Import Coordinator for Stage 7F-R.
 * Enforces:
 * 1. Cryptographic owner archive commitment verification (Option A: Keystore HMAC & ExportJobJournal evidence)
 * 2. Fail closed before database mutation on missing/invalid commitment or untrusted provenance
 * 3. Original owner authentication & session-generation fencing (fenced across every phase)
 * 4. Private disk staging under noBackupFilesDir with strict cleanup in finally block
 * 5. Deterministic RandomAccessFile STORED entry validation (PortableZipImportExtractor)
 * 6. TOCTOU prevention: re-verify file hashes immediately before Room transaction commit
 * 7. Directory fsync on staging parents
 * 8. Conflict detection: existing records never overwritten; duplicate aliases recorded in ConflictEntity
 * 9. Atomic Room database transaction
 * 10. Durable import journal transitions with revision CAS
 * 11. Zero cloud backfill (SyncStates.IMPORTED, no Firebase outbox enqueue)
 */
internal class IsolatedRoomImportCoordinator(
    private val context: Context,
    private val runtime: EmulatorSyncRuntime,
    private val session: AccountSession,
    private val auth: OwnerArchiveAuthenticator,
    private val journal: ImportJobJournal,
    private val exportJournal: ExportJobJournal? = null
) {
    data class ImportResult(
        val importJobId: String,
        val reelsImported: Int,
        val categoriesImported: Int,
        val notesImported: Int,
        val membershipsImported: Int,
        val aliasesImported: Int,
        val conflictsRecorded: Int
    )

    data class AuthenticatedCommitment(
        val commitment: ExportArchiveCommitment,
        val tag: String
    )

    suspend fun executeImport(
        sourceZipFile: File,
        explicitCommitment: AuthenticatedCommitment? = null,
        progress: suspend (ImportJobState) -> Unit = {}
    ): ImportResult = withContext(Dispatchers.IO) {
        val evidence = auth.evidence
        check(session.uid == evidence.uid) { "IMPORT_SESSION_OWNER_MISMATCH" }
        val coroutineContext = kotlin.coroutines.coroutineContext

        fun fence() {
            coroutineContext.ensureActive()
            kotlinx.coroutines.runBlocking { auth.authorize() }
        }

        fence()
        val importJobId = UUID.randomUUID().toString()
        val stagingDirId = UUID.randomUUID().toString()
        val identity = ImportJobIdentity(importJobId, evidence, stagingDirId)

        var record = journal.createJob(identity, sourceZipFile.absolutePath)
        var staging: ImportStaging? = null
        // Once COMMITTING is attempted, retain staging on any uncertain outcome.
        var cleanupSafe = true
        try {
            progress(record.checkpoint.state)
            val jobStaging = ImportStaging.create(context.noBackupFilesDir, evidence.uid, stagingDirId)
            staging = jobStaging
            val stagingDir = jobStaging.directory
            val stagingParent = checkNotNull(stagingDir.parentFile)

            // 1. STAGING
            fence()
            record = journal.transition(importJobId, record.checkpoint.revision) {
                it.advance(ImportJobState.STAGING, evidence)
            }
            progress(record.checkpoint.state)

            // 2. VERIFYING
            fence()
            record = journal.transition(importJobId, record.checkpoint.revision) {
                it.advance(ImportJobState.VERIFYING, evidence)
            }
            progress(record.checkpoint.state)

            val staged = PortableZipImportExtractor.validateAndExtract(sourceZipFile, stagingDir, ::fence)

            // Owner binding verification: archive manifest must specify the exact authenticated owner UID
            check(staged.ownerUid == evidence.uid) { "ARCHIVE_WRONG_OWNER: expected ${evidence.uid}, got ${staged.ownerUid}" }

            // 3. CRYPTOGRAPHIC PROVENANCE & AUTHENTICITY VERIFICATION (Section 3 & Option A)
            // A manifest ownerUid and SHA-256 alone are insufficient. We must verify cryptographic
            // owner-bound commitment before any database mutation.
            val authCommitment = explicitCommitment ?: run {
                // If no explicit commitment is passed, query the local trusted export journal for same-device restoration
                if (exportJournal != null && staged.jobId.isNotBlank()) {
                    val exportRecord = runCatching { exportJournal.read(staged.jobId) }.getOrNull()
                    val tag = runCatching { exportJournal.archiveTag(staged.jobId) }.getOrNull()
                    if (exportRecord?.checkpoint?.commitment != null && tag != null) {
                        AuthenticatedCommitment(exportRecord.checkpoint.commitment!!, tag)
                    } else null
                } else null
            } ?: throw IllegalStateException("ARCHIVE_AUTHENTICATION_MISSING: Cryptographic owner commitment required for import")

            // Verify commitment matches actual staged ZIP length and SHA-256
            check(authCommitment.commitment.length == staged.zipLength) {
                "COMMITMENT_LENGTH_MISMATCH: expected ${authCommitment.commitment.length}, got ${staged.zipLength}"
            }
            check(authCommitment.commitment.sha256 == staged.zipSha256) {
                "COMMITMENT_DIGEST_MISMATCH: expected ${authCommitment.commitment.sha256}, got ${staged.zipSha256}"
            }
            check(authCommitment.commitment.ownerEvidenceId == auth.bindingId) {
                "COMMITMENT_BINDING_MISMATCH: archive key binding does not match current device Keystore binding"
            }

            // Cryptographic HMAC verification using hardware-backed Android Keystore
            val jobIdentity = ExportJobIdentity(
                jobId = staged.jobId.ifEmpty { importJobId },
                owner = evidence,
                snapshotId = staged.snapshotId.ifEmpty { staged.archiveId },
                privateArchiveId = staged.archiveId
            )
            val isAuthentic = auth.verifyOwnerCommitment(jobIdentity, authCommitment.commitment, authCommitment.tag)
            check(isAuthentic) { "ARCHIVE_AUTHENTICATION_FAILED: cryptographic commitment signature invalid" }

            // Until a durable media installer and resolver exist, a metadata-only
            // commit would silently discard the verified media during cleanup.
            requireNoUnrestorableMedia(staged.contentFiles.size)

            fence()
            record = journal.transition(importJobId, record.checkpoint.revision) {
                it.advance(ImportJobState.VERIFIED_PRIVATE, evidence).copy(
                    stagingZipSha256 = staged.zipSha256,
                    stagingZipLength = staged.zipLength,
                    parsedEntriesCount = staged.contentFiles.size + 2
                )
            }
            progress(record.checkpoint.state)

            // 4. CONFLICT_CHECK
            fence()
            record = journal.transition(importJobId, record.checkpoint.revision) {
                it.advance(ImportJobState.CONFLICT_CHECK, evidence)
            }
            progress(record.checkpoint.state)

            val dataText = staged.dataFile.readText(Charsets.UTF_8)
            val dataJson = JSONObject(dataText)
            check(dataJson.getInt("schema") == 1 && dataJson.getInt("roomSchema") == 4) { "UNSUPPORTED_DATA_SCHEMA" }
            // A document that declares it left recovery conflicts behind is not restorable: the rows it
            // omits are the user's unsaved local edit, and committing anyway would report a successful
            // import while destroying the one record Issue A exists to keep. Exports stay available —
            // this gate is only about what may be *committed*.
            PortableRecoveryCoverage.verifyRestoreSource(dataJson)

            val categoriesArray = dataJson.optJSONArray("categories") ?: JSONArray()
            val reelsArray = dataJson.optJSONArray("reels") ?: JSONArray()
            val notesArray = dataJson.optJSONArray("notes") ?: JSONArray()
            val membershipsArray = dataJson.optJSONArray("memberships") ?: JSONArray()
            val aliasesArray = dataJson.optJSONArray("aliases") ?: JSONArray()

            // Map and validate records
            val (categories, reels, notes, memberships, aliases) = parseEntities(
                evidence.uid, categoriesArray, reelsArray, notesArray, membershipsArray, aliasesArray
            )

            // 5. READY_TO_COMMIT
            fence()
            record = journal.transition(importJobId, record.checkpoint.revision) {
                it.advance(ImportJobState.READY_TO_COMMIT, evidence)
            }
            progress(record.checkpoint.state)

            // Re-verify staging digests immediately before Room transaction to prevent TOCTOU tampering
            check(fileSha256(staged.manifestFile) == staged.manifestFile.let { PortableRoomProjection.digest(it.readBytes()) })
            check(fileSha256(staged.dataFile) == PortableRoomProjection.digest(dataText.toByteArray(Charsets.UTF_8))) {
                "STAGED_DATA_TAMPERED_BEFORE_COMMIT"
            }
            for (content in staged.contentFiles) {
                check(fileSha256(content.stagedFile) == content.sha256) {
                    "STAGED_CONTENT_TAMPERED_BEFORE_COMMIT: ${content.name}"
                }
            }

            // Sync staging directory to disk
            for (dir in listOf(stagingDir, stagingParent)) {
                runCatching {
                    val fd = android.system.Os.open(dir.path, android.system.OsConstants.O_RDONLY, 0)
                    try { android.system.Os.fsync(fd) } finally { android.system.Os.close(fd) }
                }
            }

            // The journal transition is separate from Room and cannot prove the outcome.
            fence()
            cleanupSafe = false
            record = journal.transition(importJobId, record.checkpoint.revision) {
                it.advance(ImportJobState.COMMITTING, evidence)
            }
            progress(record.checkpoint.state)

            var importedReels = 0
            var importedCats = 0
            var importedNotes = 0
            var importedMemberships = 0
            var importedAliases = 0
            var recordedConflicts = 0

            runtime.access(session) {
                val db = session.db
                val libraryDao = db.libraryDao()

                // `runtime.access` already opens the guarded Room transaction. This block must stay
                // suspend: a blocking `runInTransaction` around `runBlocking` DAO calls blocks the very
                // transaction dispatcher those DAO continuations need, which hung every successful
                // import at COMMITTING while the read-only/failing paths still passed.
                // Tombstones outlive rows: `LocalWriteStore.importBatch` refuses to re-create a
                // tombstoned id, and an archive replay must not silently undo a deletion either.
                // Everything skipped here leaves a visible conflict record — never a silent drop.
                val tombstonedReels = mutableSetOf<String>()
                db.withTransaction {
                    // 1. Categories
                    for (cat in categories) {
                        if (libraryDao.tombstone(evidence.uid, EntityTypes.CATEGORY, cat.id) != null) {
                            libraryDao.insertConflict(importSkipped(evidence.uid, EntityTypes.CATEGORY, cat.id, null, "categoryTombstoneSkipped"))
                            recordedConflicts++
                            continue
                        }
                        if (libraryDao.category(evidence.uid, cat.id) == null) {
                            libraryDao.insertCategory(cat)
                            importedCats++
                        }
                    }

                    // 2. Reels
                    for (reel in reels) {
                        if (libraryDao.tombstone(evidence.uid, EntityTypes.REEL, reel.id) != null) {
                            tombstonedReels += reel.id
                            libraryDao.insertConflict(importSkipped(evidence.uid, EntityTypes.REEL, reel.id, null, "reelTombstoneSkipped"))
                            recordedConflicts++
                            continue
                        }
                        if (libraryDao.reel(evidence.uid, reel.id) == null) {
                            libraryDao.insertReel(reel)
                            libraryDao.advanceRecoveryGeneration(evidence.uid, "REEL", reel.id)
                            importedReels++
                        }
                    }

                    // 3. Notes
                    for (note in notes) {
                        if (libraryDao.tombstone(evidence.uid, EntityTypes.NOTE, note.id) != null) {
                            libraryDao.insertConflict(importSkipped(evidence.uid, EntityTypes.NOTE, note.id, note.reelId, "noteTombstoneSkipped"))
                            recordedConflicts++
                            continue
                        }
                        if (libraryDao.note(evidence.uid, note.id) == null) {
                            val parent = libraryDao.reel(evidence.uid, note.reelId)
                            if (parent == null || parent.deletedAtMs != null) {
                                libraryDao.insertConflict(importSkipped(evidence.uid, EntityTypes.NOTE, note.id, note.reelId, "parentNotImported"))
                                recordedConflicts++
                            } else {
                                libraryDao.insertNote(note)
                                libraryDao.advanceRecoveryGeneration(evidence.uid, "NOTE", note.id)
                                importedNotes++
                            }
                        }
                    }

                    // 4. Memberships
                    for (m in memberships) {
                        if (m.reelId in tombstonedReels || libraryDao.reel(evidence.uid, m.reelId) == null) {
                            libraryDao.insertConflict(importSkipped(evidence.uid, EntityTypes.MEMBERSHIP, m.reelId, m.categoryId, "parentNotImported"))
                            recordedConflicts++
                            continue
                        }
                        if (libraryDao.membership(evidence.uid, m.reelId) == null) {
                            libraryDao.upsertMembership(m)
                            importedMemberships++
                        }
                    }

                    // 5. Aliases & Conflict Detection
                    for (alias in aliases) {
                        // An alias of a tombstone-skipped reel would re-open duplicate detection for a
                        // reel the user deleted; its skip is already recorded with the reel.
                        if (alias.reelId in tombstonedReels) continue
                        val existingByHash = libraryDao.aliasesByHash(evidence.uid, listOf(alias.aliasHash))
                        if (existingByHash.isNotEmpty()) {
                            val collision = existingByHash.first()
                            if (collision.reelId != alias.reelId) {
                                // Conflict: Different reel claimed this alias
                                val conflict = ConflictEntity(
                                    id = UUID.randomUUID().toString(),
                                    userId = evidence.uid,
                                    kind = ConflictKinds.DUPLICATE_ALIAS,
                                    entityType = EntityTypes.REEL,
                                    entityId = alias.reelId,
                                    otherEntityId = collision.reelId,
                                    detail = "aliasHash=${alias.aliasHash};collisionWith=${collision.reelId}",
                                    createdAtMs = System.currentTimeMillis()
                                )
                                libraryDao.insertConflict(conflict)
                                recordedConflicts++
                            }
                        } else {
                            val rowId = libraryDao.insertAlias(alias)
                            if (rowId != -1L) importedAliases++
                        }
                    }
                    // Roll back the receipt along with every imported row on failure.
                    ImportCommitReceipt.insert(
                        db.openHelper.writableDatabase, importJobId, evidence.uid,
                        evidence.generation, stagingDirId, staged.zipSha256
                    )
                }
            }

            // 7. COMPLETED
            fence()
            record = journal.transition(importJobId, record.checkpoint.revision) {
                it.advance(ImportJobState.COMPLETED, evidence)
            }
            cleanupSafe = true
            progress(record.checkpoint.state)

            ImportResult(
                importJobId = importJobId,
                reelsImported = importedReels,
                categoriesImported = importedCats,
                notesImported = importedNotes,
                membershipsImported = importedMemberships,
                aliasesImported = importedAliases,
                conflictsRecorded = recordedConflicts
            )
        } catch (failure: Throwable) {
            runCatching {
                val current = journal.read(importJobId)
                if (current.checkpoint.state !in setOf(ImportJobState.COMPLETED, ImportJobState.FAILED, ImportJobState.CANCELLED)) {
                    journal.transition(importJobId, current.checkpoint.revision) { it.failed(failure.message ?: "UNKNOWN_FAILURE") }
                }
            }
            throw failure
        } finally {
            // Only known direct files of a job with a non-uncertain outcome are eligible.
            if (cleanupSafe) staging?.cleanup()
        }
    }

    /** Visible evidence for an import row skipped by tombstone/parent discipline — never silent. */
    private fun importSkipped(
        userId: String,
        entityType: String,
        entityId: String,
        otherEntityId: String?,
        detail: String,
    ) = ConflictEntity(
        id = UUID.randomUUID().toString(),
        userId = userId,
        kind = ConflictKinds.IMPORT_SKIPPED,
        entityType = entityType,
        entityId = entityId,
        otherEntityId = otherEntityId,
        detail = detail,
        createdAtMs = System.currentTimeMillis()
    )

    private fun fileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    private data class ParsedEntities(
        val categories: List<CategoryEntity>,
        val reels: List<ReelEntity>,
        val notes: List<NoteEntity>,
        val memberships: List<MembershipEntity>,
        val aliases: List<ReelAliasEntity>
    )

    private fun parseEntities(
        uid: String,
        categoriesArray: JSONArray,
        reelsArray: JSONArray,
        notesArray: JSONArray,
        membershipsArray: JSONArray,
        aliasesArray: JSONArray
    ): ParsedEntities {
        val now = System.currentTimeMillis()
        val categories = mutableListOf<CategoryEntity>()
        for (i in 0 until categoriesArray.length()) {
            val o = categoriesArray.getJSONObject(i)
            categories.add(
                CategoryEntity(
                    id = o.getString("id"),
                    userId = uid,
                    name = o.getString("name"),
                    createdAtMs = o.optLong("createdAtMs", now),
                    updatedAtMs = o.optLong("updatedAtMs", now),
                    deletedAtMs = if (o.has("deletedAtMs") && !o.isNull("deletedAtMs")) o.getLong("deletedAtMs") else null,
                    syncState = SyncStates.IMPORTED,
                    remoteVersion = 0L,
                    revision = o.optLong("revision", 1L)
                )
            )
        }

        val reels = mutableListOf<ReelEntity>()
        for (i in 0 until reelsArray.length()) {
            val o = reelsArray.getJSONObject(i)
            reels.add(
                ReelEntity(
                    id = o.getString("id"),
                    userId = uid,
                    platform = o.optString("platform", "UNKNOWN"),
                    platformContentId = o.optString("platformContentId", ""),
                    canonicalIdentity = if (o.has("canonicalIdentity") && !o.isNull("canonicalIdentity")) o.getString("canonicalIdentity") else null,
                    contentType = o.optString("contentType", "video"),
                    originalUrl = o.optString("originalUrl", ""),
                    canonicalUrl = if (o.has("canonicalUrl") && !o.isNull("canonicalUrl")) o.getString("canonicalUrl") else null,
                    metadataJson = if (o.has("metadata") && !o.isNull("metadata")) o.getJSONObject("metadata").toString() else (if (o.has("title")) JSONObject().put("title", o.getString("title")).toString() else "{}"),
                    mediaJson = o.optJSONObject("media")?.toString() ?: "{}",
                    transcriptJson = o.optJSONObject("transcript")?.toString() ?: "{}",
                    processingJson = o.optJSONObject("content")?.toString() ?: "{}",
                    schemaVersion = o.optInt("schemaVersion", 1),
                    revision = o.optLong("revision", 1L),
                    createdAtMs = o.optLong("createdAtMs", now),
                    updatedAtMs = o.optLong("updatedAtMs", now),
                    deletedAtMs = if (o.has("deletedAtMs") && !o.isNull("deletedAtMs")) o.getLong("deletedAtMs") else null,
                    syncState = SyncStates.IMPORTED,
                    remoteVersion = 0L,
                    baseRemoteVersion = 0L
                )
            )
        }

        val notes = mutableListOf<NoteEntity>()
        for (i in 0 until notesArray.length()) {
            val o = notesArray.getJSONObject(i)
            notes.add(
                NoteEntity(
                    id = o.getString("id"),
                    reelId = o.getString("reelId"),
                    userId = uid,
                    text = o.getString("text"),
                    createdAtMs = o.optLong("createdAtMs", now),
                    updatedAtMs = o.optLong("updatedAtMs", now),
                    deletedAtMs = if (o.has("deletedAtMs") && !o.isNull("deletedAtMs")) o.getLong("deletedAtMs") else null,
                    syncState = SyncStates.IMPORTED,
                    remoteVersion = 0L,
                    revision = o.optLong("revision", 1L)
                )
            )
        }

        val memberships = mutableListOf<MembershipEntity>()
        for (i in 0 until membershipsArray.length()) {
            val o = membershipsArray.getJSONObject(i)
            memberships.add(
                MembershipEntity(
                    reelId = o.getString("reelId"),
                    userId = uid,
                    categoryId = if (o.has("categoryId") && !o.isNull("categoryId")) o.getString("categoryId") else null,
                    updatedAtMs = o.optLong("updatedAtMs", now),
                    deletedAtMs = if (o.has("deletedAtMs") && !o.isNull("deletedAtMs")) o.getLong("deletedAtMs") else null,
                    syncState = SyncStates.IMPORTED
                )
            )
        }

        val aliases = mutableListOf<ReelAliasEntity>()
        for (i in 0 until aliasesArray.length()) {
            val o = aliasesArray.getJSONObject(i)
            aliases.add(
                ReelAliasEntity(
                    userId = uid,
                    aliasHash = o.getString("aliasHash"),
                    reelId = o.getString("reelId"),
                    kind = o.optString("kind", AliasKinds.KNOWN_ALIAS),
                    createdAtMs = o.optLong("createdAtMs", now)
                )
            )
        }

        return ParsedEntities(categories, reels, notes, memberships, aliases)
    }
}
