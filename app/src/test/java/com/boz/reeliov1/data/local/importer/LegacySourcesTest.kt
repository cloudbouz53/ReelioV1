package com.boz.reeliov1.data.local.importer

import com.boz.reeliov1.data.library.Category
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.LocalLibrarySnapshot
import com.boz.reeliov1.data.library.Page
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.local.importer.LegacyFixtures.uuid
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class LegacySourcesTest {
    private val dir: File = kotlin.io.path.createTempDirectory().toFile()
    @After fun cleanup() { dir.deleteRecursively() }

    private fun loaded(l: SourceLoad) = (l as SourceLoad.Loaded).parsed

    @Test fun snapshotFileParsesAndIsNeverModified() = runBlocking {
        val f = LegacyFixtures.writeSnapshot(File(dir, "library-snapshot.json"), LegacyFixtures.sample())
        val bytes = f.readBytes(); f.setLastModified(1_000_000_000_000)
        val p = loaded(SnapshotFileSource(f).load())
        assertTrue(p.issues.isEmpty())
        assertEquals(3, p.snapshot.categories.size); assertEquals(5, p.snapshot.reels.size); assertEquals(4, p.snapshot.memberships.size)
        assertArrayEquals(bytes, f.readBytes()); assertEquals(1_000_000_000_000, f.lastModified())
        assertEquals(listOf(f.name), dir.list()!!.toList()) // no temp/side files
    }

    @Test fun zipSourceReadsManifestAndIgnoresMedia() = runBlocking {
        val z = LegacyFixtures.writeZip(File(dir, "e.zip"), LegacyFixtures.sample())
        val p = loaded(ExportZipSource(z).load())
        assertTrue(p.issues.isEmpty()); assertEquals(5, p.snapshot.reels.size)
        assertEquals(CanonicalSnapshot.fingerprint(LegacyFixtures.sample()), CanonicalSnapshot.fingerprint(p.snapshot)) // same content as file source
    }

    @Test fun missingEmptyMalformedAndUnsupportedSources() = runBlocking {
        assertEquals(SourceLoad.Failed(SourceFailure.NOT_FOUND), SnapshotFileSource(File(dir, "nope")).load())
        assertEquals(SourceLoad.Failed(SourceFailure.NOT_FOUND), ExportZipSource(File(dir, "nope.zip")).load())
        val empty = File(dir, "empty.json").apply { writeText("") }
        assertEquals(SourceLoad.Failed(SourceFailure.MALFORMED_SOURCE), SnapshotFileSource(empty).load())
        val junk = File(dir, "junk.json").apply { writeText("{not json") }
        assertEquals(SourceLoad.Failed(SourceFailure.MALFORMED_SOURCE), SnapshotFileSource(junk).load())
        val v2 = File(dir, "v2.json").apply { writeText("""{"schema_version":2,"categories":[],"reels":[],"memberships":{}}""") }
        assertEquals(SourceLoad.Failed(SourceFailure.UNSUPPORTED_VERSION), SnapshotFileSource(v2).load())
        val notZip = File(dir, "bad.zip").apply { writeText("not a zip") }
        assertEquals(SourceLoad.Failed(SourceFailure.MALFORMED_SOURCE), ExportZipSource(notZip).load())
        val noManifest = File(dir, "nm.zip").also { java.util.zip.ZipOutputStream(it.outputStream()).use { z -> z.putNextEntry(java.util.zip.ZipEntry("x")); z.closeEntry() } }
        assertEquals(SourceLoad.Failed(SourceFailure.MALFORMED_SOURCE), ExportZipSource(noManifest).load())
        // valid empty library parses to an empty snapshot (importer decides: EmptySource)
        val ok = File(dir, "ok.json").apply { writeText("""{"schema_version":1,"categories":[],"reels":[],"memberships":{}}""") }
        assertTrue(loaded(SnapshotFileSource(ok).load()).snapshot.reels.isEmpty())
    }

    @Test fun malformedRecordIsReportedNotDropped() = runBlocking {
        val json = org.json.JSONObject(LegacyFixtures.snapshotJson(LegacyFixtures.sample()))
        json.getJSONArray("reels").getJSONObject(1).put("created_at", org.json.JSONObject.NULL)
        json.getJSONArray("reels").getJSONObject(2).put("id", "not-a-uuid")
        val f = File(dir, "m.json").apply { writeText(json.toString()) }
        val p = loaded(SnapshotFileSource(f).load())
        assertEquals(2, p.issues.count { it.code == IssueCode.MALFORMED_RECORD })
        assertTrue(p.issues.none { it.detail.contains("Title") }) // no content in issues
    }

    @Test fun duplicateIdsAndMissingCategoryAreIssues() {
        val s = LegacyFixtures.sample()
        val dupReel = s.copy(reels = s.reels + s.reels.first())
        assertTrue(LegacyParser.validate(dupReel).any { it.code == IssueCode.DUPLICATE_REEL_ID && it.location == uuid(1) })
        assertTrue(LegacyParser.validate(dupReel).any { it.code == IssueCode.DUPLICATE_NOTE_ID })
        val dupCat = s.copy(categories = s.categories + s.categories.first())
        assertTrue(LegacyParser.validate(dupCat).any { it.code == IssueCode.DUPLICATE_CATEGORY_ID })
        val missing = s.copy(memberships = s.memberships + (uuid(5) to uuid(1999)))
        assertTrue(LegacyParser.validate(missing).any { it.code == IssueCode.MEMBERSHIP_UNKNOWN_CATEGORY })
        val orphan = s.copy(memberships = s.memberships + (uuid(99) to uuid(1001)))
        assertTrue(LegacyParser.validate(orphan).any { it.code == IssueCode.MEMBERSHIP_UNKNOWN_REEL })
    }

    // ---- paged HTTP
    private class FakeApi(val s: LocalLibrarySnapshot, val failCall: Int = -1) : LegacyPagedApi {
        var calls = 0
        private fun <T> page(all: List<T>, o: Int, l: Int): DataResult<Page<T>> =
            if (calls++ == failCall) DataResult.Failure(DataFailure.BACKEND_UNAVAILABLE, true) else DataResult.Success(Page(all.drop(o).take(l), o, l))
        override suspend fun categories(offset: Int, limit: Int) = page(s.categories, offset, limit)
        override suspend fun reels(offset: Int, limit: Int) = page(s.reels, offset, limit)
        override suspend fun categoryReels(categoryId: String, offset: Int, limit: Int) =
            page(s.reels.filter { s.memberships[it.id] == categoryId }, offset, limit)
    }

    @Test fun pagedSourceAssemblesAllPagesAndMemberships() = runBlocking {
        val s = LegacyFixtures.sample()
        val p = loaded(PagedHttpSource(FakeApi(s), pageSize = 2).load())
        assertTrue(p.issues.isEmpty())
        assertEquals(CanonicalSnapshot.fingerprint(s), CanonicalSnapshot.fingerprint(p.snapshot))
    }

    @Test fun anyFailedPageFailsWholeLoadRetryably() = runBlocking {
        val s = LegacyFixtures.sample()
        for (fail in 0..6) {
            val r = PagedHttpSource(FakeApi(s, failCall = fail), pageSize = 2).load()
            assertEquals("fail at call $fail", SourceLoad.Failed(SourceFailure.UNAVAILABLE, true), r)
        }
    }

    @Test fun emptyServerResponseIsAnEmptySnapshotNotAnError() = runBlocking {
        val p = loaded(PagedHttpSource(FakeApi(LocalLibrarySnapshot())).load())
        assertTrue(p.snapshot.reels.isEmpty() && p.snapshot.categories.isEmpty()) // importer maps to EmptySource; never erases
    }

    @Test fun pagingDriftProducingDuplicateIdsIsBlocked() = runBlocking {
        val s = LegacyFixtures.sample()
        val drift = object : LegacyPagedApi by FakeApi(s) {
            override suspend fun reels(offset: Int, limit: Int): DataResult<Page<Reel>> =
                DataResult.Success(Page(if (offset == 0) s.reels.take(limit) else s.reels.take(1), offset, limit))
        }
        assertTrue(loaded(PagedHttpSource(drift, pageSize = 4).load()).issues.any { it.code == IssueCode.DUPLICATE_REEL_ID })
    }

    @Test fun fingerprintIsOrderIndependent() {
        val s = LegacyFixtures.sample()
        val shuffled = s.copy(categories = s.categories.reversed(), reels = s.reels.reversed())
        assertEquals(CanonicalSnapshot.fingerprint(s), CanonicalSnapshot.fingerprint(shuffled))
        assertNotEquals(CanonicalSnapshot.fingerprint(s), CanonicalSnapshot.fingerprint(s.copy(reels = s.reels.drop(1))))
    }

    // ---- backup
    @Test fun backupIsVerifiedRestorableAndTamperEvident() = runBlocking {
        val s = LegacyFixtures.sample()
        val b = ImportBackup(File(dir, "bk"))
        val ok = b.create("snapshot-file", s, 0, 1L) as ImportBackup.Result.Ok
        val restored = b.read(ok.dir)!!
        assertEquals(CanonicalSnapshot.fingerprint(s), CanonicalSnapshot.fingerprint(restored))
        assertEquals(s.memberships, restored.memberships)
        assertEquals(ok.dir, (b.create("snapshot-file", s, 0, 2L) as ImportBackup.Result.Ok).dir) // idempotent reuse
        File(ok.dir, "legacy-source.json").appendText(" ")
        assertNull(b.read(ok.dir)) // tampered
        assertTrue(b.create("snapshot-file", s, 0, 3L) is ImportBackup.Result.Ok) // re-created & verified
        assertNotNull(b.read(ok.dir))
    }

    @Test fun backupFailureIsReported() = runBlocking {
        val blocker = File(dir, "file").apply { writeText("x") }
        assertTrue(ImportBackup(File(blocker, "sub")).create("x", LegacyFixtures.sample(), 0, 1) is ImportBackup.Result.Failed)
    }

    // ---- mapper
    @Test fun mapperPreservesIdsAndLosslessMetadata() {
        val r = LegacyFixtures.reel(7, revision = 3, aliases = listOf("https://example.com/c/7"))
        val e = LegacyMapper.reel("u", r)
        assertEquals(r.id, e.id); assertEquals(3L, e.revision); assertEquals("IMPORTED", e.syncState); assertEquals(0L, e.remoteVersion)
        val legacy = org.json.JSONObject(e.metadataJson).getJSONObject("_legacy")
        assertEquals(LegacyFixtures.T2, legacy.getString("updated_at")) // sub-second precision retained
        assertEquals(3, LegacyMapper.aliases(r).size) // identity + canonical + original (duplicate alias URL collapsed)
        assertEquals("null", e.transcriptJson)
    }

}
