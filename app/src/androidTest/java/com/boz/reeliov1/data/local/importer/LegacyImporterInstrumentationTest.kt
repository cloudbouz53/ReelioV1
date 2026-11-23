package com.boz.reeliov1.data.local.importer

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.LocalLibrarySnapshot
import com.boz.reeliov1.data.library.Page
import com.boz.reeliov1.data.library.ContentType
import com.boz.reeliov1.data.library.LanguageResult
import com.boz.reeliov1.data.library.MediaReference
import com.boz.reeliov1.data.library.MediaState
import com.boz.reeliov1.data.library.Platform
import com.boz.reeliov1.data.library.ProcessingStatus
import com.boz.reeliov1.data.library.R2Reference
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.ReelIdentity
import com.boz.reeliov1.data.library.ReelMedia
import com.boz.reeliov1.data.library.ReelMetadata
import com.boz.reeliov1.data.library.ReelNote
import com.boz.reeliov1.data.library.ReelProcessing
import com.boz.reeliov1.data.library.Transcript
import com.boz.reeliov1.data.library.TranscriptSegment
import com.boz.reeliov1.data.local.*
import com.boz.reeliov1.data.local.importer.LegacyFixtures.uuid
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LegacyImporterInstrumentationTest : RoomTestBase() {
    private lateinit var work: File
    private val user = U1

    @Before fun setUp() { work = File(context.cacheDir, "imp-${System.nanoTime()}").apply { mkdirs() } }
    @After fun tearDown() { work.deleteRecursively(); context.deleteDatabase("stage3-restart.db") }

    private class MemSource(val s: LocalLibrarySnapshot, override val label: String = "mem") : LegacySource {
        override suspend fun load() = SourceLoad.Loaded(ParsedLegacy(s, LegacyParser.validate(s)))
    }
    private fun importer(db: ReelioDatabase, batch: Int = 2, hook: suspend (Int) -> Unit = {}, bk: File = File(work, "bk")) =
        LegacyImporter(db, LocalWriteStore(db, now = { 99L }), ImportBackup(bk), batchSize = batch, now = { 99L }, beforeBatch = hook)
    private fun count(db: ReelioDatabase, table: String) = db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM $table").use { it.moveToFirst(); it.getInt(0) }
    private fun completed(o: ImportOutcome) = (o as? ImportOutcome.Completed ?: fail("expected Completed but was $o")).let { o.report }
    private fun fkViolations(db: ReelioDatabase) = db.openHelper.readableDatabase.query("PRAGMA foreign_key_check").use { it.count }
    private fun fail(m: String): Nothing = throw AssertionError(m)

    private fun assertFullyImported(db: ReelioDatabase, s: LocalLibrarySnapshot = LegacyFixtures.sample()) {
        assertEquals(s.categories.size, count(db, "category")); assertEquals(s.reels.size, count(db, "reel"))
        assertEquals(s.reels.sumOf { it.notes.size }, count(db, "note")); assertEquals(s.memberships.size, count(db, "membership"))
        assertEquals(0, count(db, "pending_mutation")); assertEquals(0, fkViolations(db))
    }

    // ---------------- sources end to end

    /**
     * P8 audit: the legacy snapshot carries far more than ids and titles. AI output per language, the
     * transcript, the persisted R2 reference and the note bodies must all arrive intact, through the
     * *file* path an existing installation actually uses (not an in-memory fixture that skips JSON).
     */
    @Test fun aiOutputsTranscriptR2ReferenceAndNoteBodiesSurviveMigration() = runBlocking {
        val reelId = uuid(1)
        val aiAr = LanguageResult(
            explanation = "شرح عربي", summary = "ملخص عربي",
            keyPoints = listOf("نقطة أولى", "نقطة ثانية"), tags = listOf("وسم"), title = "عنوان عربي"
        )
        val aiEn = LanguageResult(
            explanation = "english explanation", summary = "english summary",
            keyPoints = listOf("point one"), tags = listOf("tag"), title = "english title"
        )
        val rich = Reel(
            id = reelId,
            identity = ReelIdentity(
                Platform.YOUTUBE, "yt1", "youtube:1", ContentType.VIDEO,
                "https://example.com/v/1", "https://example.com/c/1", listOf("https://example.com/alias/1")
            ),
            metadata = ReelMetadata(title = "Rich reel", description = "desc", durationMs = 61_000L),
            media = ReelMedia(
                video = MediaReference(
                    state = MediaState.PERSISTED,
                    persistent = R2Reference(
                        objectKey = "u/0123456789abcdef0123456789abcdef/video/rich-one.mp4", mimeType = "video/mp4",
                        sizeBytes = 1_048_576L, persistedAt = LegacyFixtures.T1,
                        // SHA-256 of "Reelio public synthetic R2 fixture".
                    sha256 = "de274e5d4dd803e73c9c9da2d02e8c4c5d6a173a89222f4758965f5e9bbb6f95"
                    )
                )
            ),
            transcript = Transcript(
                text = "full transcript body", language = "ar", provider = "groq",
                providerModel = "whisper-large-v3", startedAt = LegacyFixtures.T1, completedAt = LegacyFixtures.T2,
                segments = listOf(TranscriptSegment("segment one", 0L, 1_000L))
            ),
            processing = ReelProcessing(
                status = ProcessingStatus.COMPLETED, version = 3, groqModel = "llama-3",
                startedAt = LegacyFixtures.T1, completedAt = LegacyFixtures.T2,
                ar = aiAr, en = aiEn
            ),
            revision = 7, createdAt = LegacyFixtures.T1, updatedAt = LegacyFixtures.T2,
            notes = listOf(ReelNote(uuid(5001), "ملاحظة المستخدم", LegacyFixtures.T1, LegacyFixtures.T2))
        )
        val snapshot = LocalLibrarySnapshot(
            listOf(LegacyFixtures.category(1)), listOf(rich), mapOf(reelId to uuid(1001))
        )
        val db = memoryDb()
        val file = LegacyFixtures.writeSnapshot(File(work, "rich-snapshot.json"), snapshot)
        assertTrue(completed(importer(db).import(user, SnapshotFileSource(file))).verification.passed)

        val entity = requireNotNull(db.libraryDao().reel(user, reelId))
        val processing = entity.processingJson
        val transcript = entity.transcriptJson
        val media = entity.mediaJson

        // AI output, both languages, including list-valued fields.
        for (sentinel in listOf("شرح عربي", "ملخص عربي", "نقطة أولى", "نقطة ثانية", "وسم", "عنوان عربي")) {
            assertTrue("processingJson lost AI content: $sentinel", processing.contains(sentinel))
        }
        for (sentinel in listOf("english explanation", "english summary", "point one", "english title")) {
            assertTrue("processingJson lost AI content: $sentinel", processing.contains(sentinel))
        }
        // Transcript text, segment and provider provenance.
        for (sentinel in listOf("full transcript body", "segment one", "whisper-large-v3")) {
            assertTrue("transcriptJson lost content: $sentinel", transcript.contains(sentinel))
        }
        // The R2 reference is what makes the media recoverable on another device. Assert it structurally:
        // Android's org.json escapes '/' as '\/', so substring checks would be implementation-fragile.
        val persistent = org.json.JSONObject(media).getJSONObject("video").getJSONObject("persistent")
        assertEquals("u/0123456789abcdef0123456789abcdef/video/rich-one.mp4", persistent.getString("object_key"))
        assertEquals("video/mp4", persistent.getString("mime_type"))
        assertEquals("de274e5d4dd803e73c9c9da2d02e8c4c5d6a173a89222f4758965f5e9bbb6f95", persistent.getString("sha256"))
        // Note bodies are user-authored private content: byte-identical, never normalised.
        val notes = db.libraryDao().notesOf(user, reelId, 50)
        assertEquals(listOf("ملاحظة المستخدم"), notes.map { it.text })
        // Private note bodies must not be mirrored into any synced envelope.
        assertEquals(0, count(db, "firebase_outbox"))
    }
    @Test fun importFromSnapshotFile() = runBlocking {
        val s = LegacyFixtures.sample(); val f = LegacyFixtures.writeSnapshot(File(work, "library-snapshot.json"), s)
        val before = f.readBytes(); val db = memoryDb()
        val r = completed(importer(db).import(user, SnapshotFileSource(f)))
        assertFullyImported(db); assertEquals(5, r.totals.reels.inserted); assertTrue(r.verification.passed)
        assertArrayEquals(before, f.readBytes()) // legacy untouched
        val lib = db.libraryDao()
        assertEquals(uuid(1001), lib.membership(user, uuid(1))!!.categoryId); assertNull(lib.membership(user, uuid(5)))
        assertEquals("Title 1", org.json.JSONObject(lib.reel(user, uuid(1))!!.metadataJson).getString("title"))
        assertEquals(4L, lib.reel(user, uuid(3))!!.revision); assertEquals(SyncStates.IMPORTED, lib.reel(user, uuid(3))!!.syncState)
        assertEquals(ImportStates.COMPLETED, db.syncDao().syncState(user)!!.migrationState)
    }

    @Test fun importFromExportZip() = runBlocking {
        val db = memoryDb(); val z = LegacyFixtures.writeZip(File(work, "e.zip"), LegacyFixtures.sample()); val bytes = z.readBytes()
        assertTrue(completed(importer(db).import(user, ExportZipSource(z))).verification.passed)
        assertFullyImported(db); assertArrayEquals(bytes, z.readBytes())
    }

    private class FakeApi(val s: LocalLibrarySnapshot, var failAfter: Int = Int.MAX_VALUE) : LegacyPagedApi {
        var calls = 0
        private fun <T> page(all: List<T>, o: Int, l: Int): DataResult<Page<T>> =
            if (calls++ >= failAfter) DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, true) else DataResult.Success(Page(all.drop(o).take(l), o, l))
        override suspend fun categories(offset: Int, limit: Int) = page(s.categories, offset, limit)
        override suspend fun reels(offset: Int, limit: Int) = page(s.reels, offset, limit)
        override suspend fun categoryReels(categoryId: String, offset: Int, limit: Int) = page(s.reels.filter { s.memberships[it.id] == categoryId }, offset, limit)
    }

    @Test fun importFromPaginatedHttp() = runBlocking {
        val db = memoryDb()
        assertTrue(completed(importer(db).import(user, PagedHttpSource(FakeApi(LegacyFixtures.sample()), pageSize = 2))).verification.passed)
        assertFullyImported(db)
    }

    @Test fun failedServerResponseWritesNothingAndDoesNotEraseExistingData() = runBlocking {
        val db = memoryDb(); val s = store(db)
        s.saveReel(user, "c", reel("local-1")); val pendingBefore = count(db, "pending_mutation")
        val o = importer(db).import(user, PagedHttpSource(FakeApi(LegacyFixtures.sample(), failAfter = 2), pageSize = 2))
        assertEquals(ImportOutcome.SourceFailed(SourceFailure.UNAVAILABLE, true), o)
        assertEquals(1, count(db, "reel")); assertEquals(pendingBefore, count(db, "pending_mutation")); assertNull(db.syncDao().syncState(user))
        assertFalse(File(work, "bk").exists())
    }

    @Test fun emptySourceIsNotSuccessAndNeverErases() = runBlocking {
        val db = memoryDb(); store(db).saveReel(user, "c", reel("local-1"))
        assertEquals(ImportOutcome.EmptySource, importer(db).import(user, MemSource(LocalLibrarySnapshot())))
        assertEquals(1, count(db, "reel")); assertNull(db.syncDao().syncState(user)); assertFalse(File(work, "bk").exists())
    }

    @Test fun malformedSourceIsBlockedBeforeAnyWrite() = runBlocking {
        val db = memoryDb()
        val json = org.json.JSONObject(LegacyFixtures.snapshotJson(LegacyFixtures.sample()))
        json.getJSONArray("reels").getJSONObject(0).put("created_at", org.json.JSONObject.NULL)
        val f = File(work, "m.json").apply { writeText(json.toString()) }
        val o = importer(db).import(user, SnapshotFileSource(f)) as ImportOutcome.Blocked
        assertEquals(1, o.issues.count { it.code == IssueCode.MALFORMED_RECORD }) // dependent membership issue is reported too
        assertEquals(0, count(db, "reel")); assertEquals(0, count(db, "category")); assertNull(db.syncDao().syncState(user)); assertFalse(File(work, "bk").exists())
    }

    @Test fun duplicateIdsAndMissingCategoryBlock() = runBlocking {
        val db = memoryDb(); val s = LegacyFixtures.sample()
        val dup = importer(db).import(user, MemSource(s.copy(reels = s.reels + s.reels[0]))) as ImportOutcome.Blocked
        assertTrue(dup.issues.any { it.code == IssueCode.DUPLICATE_REEL_ID })
        val missing = importer(db).import(user, MemSource(s.copy(memberships = s.memberships + (uuid(5) to uuid(1500))))) as ImportOutcome.Blocked
        assertEquals(IssueCode.MEMBERSHIP_UNKNOWN_CATEGORY, missing.issues.single().code)
        assertEquals(0, count(db, "reel")); assertEquals(0, count(db, "category"))
    }

    // ---------------- idempotency, interruption, rollback
    @Test fun repeatedImportIsANoOp() = runBlocking {
        val db = memoryDb(); val imp = importer(db); val src = MemSource(LegacyFixtures.sample())
        completed(imp.import(user, src))
        val snapshot = dump(db)
        val second = completed(imp.import(user, src)) // checkpoint already DONE for this fingerprint: verify only
        assertEquals(snapshot, dump(db)); assertTrue(second.resumedFromCheckpoint); assertEquals(0, second.batchesCommitted)
        assertTrue(second.verification.passed); assertFullyImported(db)
        // forced full replay (checkpoint lost): every row is already present, nothing inserted, no new conflicts
        db.openHelper.writableDatabase.execSQL("DELETE FROM sync_state")
        val third = completed(imp.import(user, src))
        assertEquals(snapshot.filter { it.first != "sync_state" }, dump(db)); assertFalse(third.resumedFromCheckpoint)
        val t = third.totals
        assertEquals(0, t.reels.inserted + t.notes.inserted + t.categories.inserted + t.memberships.inserted + t.aliases.inserted)
        assertEquals(5, t.reels.alreadyPresent); assertEquals(3, t.categories.alreadyPresent); assertEquals(2, t.notes.alreadyPresent); assertEquals(4, t.memberships.alreadyPresent)
        assertEquals(0, t.conflictsRecorded); assertFullyImported(db)
    }

    private fun dump(db: ReelioDatabase) = listOf("category", "reel", "note", "membership", "reel_alias", "tombstone", "conflict", "pending_mutation").map { t ->
        db.openHelper.readableDatabase.query("SELECT * FROM $t ORDER BY 1,2").use { c ->
            buildList { while (c.moveToNext()) add((0 until c.columnCount).joinToString("|") { i -> c.getString(i) ?: "∅" }) }
        }.let { t to it }
    }

    @Test fun interruptedImportResumesFromCheckpointWithoutDuplicates() = runBlocking {
        val db = memoryDb(); val src = MemSource(LegacyFixtures.sample())
        val interrupted = importer(db, hook = { if (it == 4) throw IllegalStateException("kill") }).import(user, src)
        assertEquals(ImportOutcome.Interrupted("IllegalStateException", 4), interrupted)
        val st = db.syncDao().syncState(user)!!
        assertEquals(ImportStates.IN_PROGRESS, st.migrationState) // never marked successful
        assertTrue(st.migrationCheckpoint!!.startsWith("v1|") && count(db, "reel") in 1..4)
        val resumedReport = completed(importer(db).import(user, src))
        assertTrue(resumedReport.resumedFromCheckpoint)
        assertEquals(0, resumedReport.totals.categories.inserted + resumedReport.totals.categories.alreadyPresent) // finished phases not redone
        assertFullyImported(db)
        assertEquals(ImportStates.COMPLETED, db.syncDao().syncState(user)!!.migrationState)
        val once = memoryDb().also { completed(importer(it).import(user, src)) }
        assertEquals(dump(once).filter { it.first != "conflict" }, dump(db).filter { it.first != "conflict" }) // same end state as uninterrupted
    }

    @Test fun checkpointSurvivesDatabaseCloseAndReopen() = runBlocking {
        val src = MemSource(LegacyFixtures.sample())
        var db = fileDb("stage3-restart.db")
        assertTrue(importer(db, hook = { if (it == 3) throw IllegalStateException("kill") }).import(user, src) is ImportOutcome.Interrupted)
        db.close(); db = fileDb("stage3-restart.db")
        assertEquals(ImportStates.IN_PROGRESS, db.syncDao().syncState(user)!!.migrationState)
        assertTrue(completed(importer(db).import(user, src)).resumedFromCheckpoint)
        assertFullyImported(db)
        db.close(); db = fileDb("stage3-restart.db")
        assertEquals(ImportStates.COMPLETED, db.syncDao().syncState(user)!!.migrationState); assertFullyImported(db)
    }

    @Test fun failingBatchRollsBackItsRowsAndCheckpointThenResumes() = runBlocking {
        val db = memoryDb(); val src = MemSource(LegacyFixtures.sample())
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_note BEFORE INSERT ON note BEGIN SELECT RAISE(ABORT,'injected'); END")
        val o = importer(db, batch = 10).import(user, src)
        assertTrue(o is ImportOutcome.Interrupted)
        assertEquals(0, count(db, "note"))
        // categories(1 batch) + reels(1 batch) committed; the notes batch rolled back including its checkpoint
        assertEquals(5, count(db, "reel")); assertTrue(db.syncDao().syncState(user)!!.migrationCheckpoint!!.endsWith("|NOTES|0"))
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_note")
        assertTrue(completed(importer(db, batch = 10).import(user, src)).verification.passed); assertFullyImported(db)
    }

    @Test fun importBatchIsAtomicAndNeverTouchesQueue() = runBlocking {
        val db = memoryDb(); val s = store(db)
        val r = LegacyMapper.reel(user, LegacyFixtures.reel(1)); val c = LegacyMapper.category(user, LegacyFixtures.category(1))
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_cat BEFORE INSERT ON category BEGIN SELECT RAISE(ABORT,'injected'); END")
        try { s.importBatch(user, ImportBatch(categories = listOf(c), reels = listOf(r)), ImportProgress("X", "cp")); fail("should throw") } catch (_: android.database.sqlite.SQLiteException) {}
        assertEquals(0, count(db, "reel")); assertNull(db.syncDao().syncState(user))
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_cat")
        val first = s.importBatch(user, ImportBatch(categories = listOf(c), reels = listOf(r)), ImportProgress("X", "cp"))
        val replay = s.importBatch(user, ImportBatch(categories = listOf(c), reels = listOf(r)), ImportProgress("X", "cp"))
        assertEquals(1, first.reels.inserted); assertEquals(0, replay.reels.inserted); assertEquals(1, replay.reels.alreadyPresent)
        assertEquals(0, count(db, "pending_mutation"))
    }

    @Test fun incompleteImportCanNeverBeMarkedCompletedWhenVerificationFails() = runBlocking {
        val db = memoryDb()
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER eat_alias AFTER INSERT ON reel_alias BEGIN DELETE FROM reel_alias WHERE aliasHash = NEW.aliasHash; END")
        val o = importer(db).import(user, MemSource(LegacyFixtures.sample())) as ImportOutcome.VerificationFailed
        assertTrue(o.report.verification.missingIds.any { it.startsWith("alias:") })
        assertEquals(ImportStates.VERIFY_FAILED, db.syncDao().syncState(user)!!.migrationState)
    }

    // ---------------- data integrity vs existing Room data
    @Test fun duplicateAliasesKeepBothReelsAndRecordOneConflict() = runBlocking {
        val db = memoryDb(); val s0 = LegacyFixtures.sample()
        val s = s0.copy(reels = s0.reels + LegacyFixtures.reel(6, canonical = "https://example.com/c/1", identity = "youtube:6"))
        val r = completed(importer(db).import(user, MemSource(s)))
        assertEquals(6, count(db, "reel")); assertEquals(1, db.libraryDao().openConflictCount(user))
        assertEquals(ConflictKinds.DUPLICATE_ALIAS, db.openHelper.readableDatabase.query("SELECT kind FROM conflict").use { it.moveToFirst(); it.getString(0) })
        assertTrue(r.totals.aliases.keptLocal >= 1)
        completed(importer(db).import(user, MemSource(s))); assertEquals(1, db.libraryDao().openConflictCount(user)) // no pile-up
    }

    @Test fun tombstonesArePreservedAndNeverResurrected() = runBlocking {
        val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
        s.saveReel(user, "a", reel(uuid(3))); s.deleteReel(user, "b", uuid(3))        // tombstone rev 2 < imported rev 4
        s.createCategory(user, "c", uuid(1003), "gone"); s.deleteCategory(user, "d", uuid(1003))
        val pending = count(db, "pending_mutation")
        val r = completed(importer(db).import(user, MemSource(LegacyFixtures.sample())))
        assertNotNull(lib.reel(user, uuid(3))!!.deletedAtMs) // still deleted, local row untouched
        assertEquals(1, r.totals.reels.tombstoneSkipped); assertEquals(1, r.totals.categories.tombstoneSkipped)
        assertNotNull(lib.tombstone(user, EntityTypes.REEL, uuid(3)))
        assertNull(lib.membership(user, uuid(4))) // membership into tombstoned category skipped, reel 4 imported unfiled
        assertNotNull(lib.reel(user, uuid(4)))
        val kinds = db.openHelper.readableDatabase.query("SELECT kind, entityType FROM conflict ORDER BY kind, entityType").use { c -> buildList { while (c.moveToNext()) add(c.getString(0) to c.getString(1)) } }
        assertTrue(kinds.contains(ConflictKinds.DELETE_VS_EDIT to EntityTypes.REEL)) // higher imported revision flagged for review (unresolved by policy)
        assertTrue(kinds.contains(ConflictKinds.IMPORT_SKIPPED to EntityTypes.MEMBERSHIP))
        assertEquals(pending, count(db, "pending_mutation"))
    }

    @Test fun existingRoomDataIsPreservedAndNewerLocalNotOverwritten() = runBlocking {
        val db = memoryDb(); val s = store(db); val lib = db.libraryDao()
        s.saveReel(user, "a", reel(uuid(2)).copy(metadataJson = "{\"title\":\"LOCAL\"}"), listOf(AliasInput(AliasKinds.CANONICAL_URL, "https://example.com/c/2")))
        s.updateReel(user, "b", uuid(2)) { it }                         // local revision 2
        s.saveReel(user, "c", reel("local-only")); s.createCategory(user, "d", uuid(1001), "Local name")
        s.addNote(user, "e", note("n-local", uuid(2)))
        val before = dump(db).toMap(); val pending = count(db, "pending_mutation")
        val r = completed(importer(db).import(user, MemSource(LegacyFixtures.sample())))
        val after = dump(db).toMap()
        assertEquals("LOCAL", org.json.JSONObject(lib.reel(user, uuid(2))!!.metadataJson).getString("title"))
        assertEquals(SyncStates.PENDING, lib.reel(user, uuid(2))!!.syncState)
        assertEquals("Local name", lib.category(user, uuid(1001))!!.name)
        assertNotNull(lib.reel(user, "local-only"))
        assertEquals(1, r.totals.reels.keptLocal); assertEquals(1, r.totals.categories.keptLocal)
        assertEquals(pending, count(db, "pending_mutation")); assertEquals(before["pending_mutation"], after["pending_mutation"])
        // every pre-existing row is byte-identical after the import
        for (t in listOf("reel", "category", "note", "reel_alias")) assertTrue("$t rows preserved", after.getValue(t).containsAll(before.getValue(t)))
        assertTrue(db.libraryDao().openConflictCount(user) >= 2)
        assertEquals(0, fkViolations(db))
    }

    @Test fun existingMembershipIsNotOverwritten() = runBlocking {
        val db = memoryDb(); val s = store(db)
        s.createCategory(user, "c1", uuid(1002), "X"); s.saveReel(user, "c2", reel(uuid(1)).copy(syncState = SyncStates.IMPORTED))
        // local membership for reel 1 points elsewhere than the imported one
        db.libraryDao().upsertMembership(MembershipEntity(uuid(1), user, uuid(1002), 1, null, SyncStates.PENDING))
        completed(importer(db).import(user, MemSource(LegacyFixtures.sample())))
        assertEquals(uuid(1002), db.libraryDao().membership(user, uuid(1))!!.categoryId)
    }

    @Test fun importedDataIsAccountScoped() = runBlocking {
        val db = memoryDb(); completed(importer(db).import(U2, MemSource(LegacyFixtures.sample())))
        assertEquals(0, db.libraryDao().liveReelCount(U1)); assertEquals(5, db.libraryDao().liveReelCount(U2))
    }

    // ---------------- backup
    @Test fun preImportBackupIsVerifiedAndRestorable() = runBlocking {
        val db = memoryDb(); val s = LegacyFixtures.sample()
        val r = completed(importer(db).import(user, MemSource(s)))
        val restored = ImportBackup(File(work, "bk")).read(File(r.backupDir))!!
        assertEquals(CanonicalSnapshot.fingerprint(s), CanonicalSnapshot.fingerprint(restored)); assertEquals(r.fingerprint, CanonicalSnapshot.fingerprint(restored))
    }

    @Test fun backupFailureBlocksImport() = runBlocking {
        val db = memoryDb(); val blocker = File(work, "blocker").apply { writeText("x") }
        val o = importer(db, bk = File(blocker, "sub")).import(user, MemSource(LegacyFixtures.sample()))
        assertTrue(o is ImportOutcome.BackupFailed); assertEquals(0, count(db, "reel")); assertNull(db.syncDao().syncState(user))
    }

    // ---------------- performance (measurement only, logged)
    @Test fun measureImportOfTwoThousandReels() = runBlocking {
        val cats = (1..20).map { LegacyFixtures.category(it) }
        val reels = (1..2000).map { LegacyFixtures.reel(it, notes = listOf(LegacyFixtures.note(it))) }
        val s = LocalLibrarySnapshot(cats, reels, reels.associate { it.id to cats[it.id.takeLast(4).toInt() % 20].id })
        val db = memoryDb(); val t0 = System.nanoTime()
        val r = completed(LegacyImporter(db, store(db), ImportBackup(File(work, "bk"))).import(user, MemSource(s)))
        val ms = (System.nanoTime() - t0) / 1_000_000
        android.util.Log.i("Stage3Perf", "import 2000 reels+2000 notes+2000 memberships: ${ms}ms, batches=${r.batchesCommitted}")
        assertEquals(2000, count(db, "reel")); assertEquals(0, count(db, "pending_mutation"))
    }
}
