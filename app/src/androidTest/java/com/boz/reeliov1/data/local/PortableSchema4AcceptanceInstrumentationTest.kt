package com.boz.reeliov1.data.local

import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.management.*
import com.boz.reeliov1.data.sync.*
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile

/** Isolated Auth emulator and private Room/ZIP pipeline, with no production services. */
class PortableSchema4AcceptanceInstrumentationTest {
    @Test fun populatedSchema5ExportsAuthenticatedSchema4WithoutLedger() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName.endsWith(".validation"))
        val runtime = EmulatorSyncRuntime.configure(context, EmulatorEndpoints("127.0.0.1"), false)
        runtime.signOut()
        try {
            val s = runtime.start()
            val suffix = UUID.randomUUID().toString()
            val reel = "reel-$suffix"; val category = "category-$suffix"; val note = "note-$suffix"
            val ledger = MediaLedgerEntry("media-$suffix", s.uid, reel, "video", "key_$suffix", "b".repeat(64), 17, "PENDING", 1, 1)
            runtime.access(s) {
                // Tracked against the live schema constant so a future Room bump cannot silently
                // stale this acceptance premise again.
                assertEquals(ReelioDatabase.VERSION, s.db.openHelper.readableDatabase.version)
                val dao = s.db.libraryDao()
                dao.insertReel(ReelEntity(reel, s.uid, "YOUTUBE", reel, "YOUTUBE:$reel", "video", "https://example.invalid/$reel", null,
                    "{\"title\":\"Synthetic\"}", "{}", "null", "{\"status\":\"completed\",\"version\":1}", 1, 4, 100, 200, null, "LOCAL_ONLY", 0, 0))
                dao.insertCategory(CategoryEntity(category, s.uid, "Synthetic category", 10, 20, null, "LOCAL_ONLY", 0))
                dao.insertNote(NoteEntity(note, reel, s.uid, "Synthetic note", 30, 40, null, "LOCAL_ONLY", 0))
                dao.upsertMembership(MembershipEntity(reel, s.uid, category, 50, null, "LOCAL_ONLY"))
                dao.insertAlias(ReelAliasEntity(s.uid, "alias-$suffix", reel, AliasKinds.KNOWN_ALIAS, 60))
                s.db.mediaLedgerDao().insert(ledger)
            }
            suspend fun rawRows(): Map<String, List<List<String?>>> = runtime.access(s) {
                listOf("reel", "category", "note", "membership", "reel_alias", "media_ledger").associateWith { table ->
                    s.db.openHelper.readableDatabase.query("SELECT * FROM $table ORDER BY rowid").use { cursor ->
                        buildList {
                            while (cursor.moveToNext()) add((0 until cursor.columnCount).map { i ->
                                if (cursor.isNull(i)) null else cursor.getString(i)
                            })
                        }
                    }
                }
            }
            val before = runtime.access(s) { PortableRoomProjection.read(s.db, s.uid) }
            val rawBefore = rawRows()
            val auth = OwnerArchiveAuthenticator.capture(context, runtime, s)
            ExportJobJournal.open(context, auth).use { journal ->
                val job = journal.create(); val identity = job.checkpoint.identity
                journal.captureSnapshot(context, identity.jobId, 0)
                val result = journal.prepareArchive(context, identity.jobId, 2)
                assertEquals(ExportPublicationState.VERIFIED_PRIVATE, result.checkpoint.state)
                val archive = File(context.noBackupFilesDir, "stage7c-archives/${identity.privateArchiveId}/archive.zip")
                val commitment = requireNotNull(result.checkpoint.commitment)
                assertEquals(commitment.length, archive.length())
                assertEquals(commitment.sha256, PortableRoomProjection.digest(archive.readBytes()))
                val journalFile = File(context.noBackupFilesDir, "stage7c-export-jobs/${PortableRoomProjection.digest(s.uid.toByteArray())}.db")
                val tag = android.database.sqlite.SQLiteDatabase.openDatabase(journalFile.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery("SELECT tag FROM archives WHERE jobId=?", arrayOf(identity.jobId)).use { cursor ->
                        check(cursor.moveToFirst()); cursor.getString(0)
                    }
                }
                assertTrue(auth.verifyOwnerCommitment(identity, commitment, tag))
                ZipFile(archive).use { zip ->
                    val manifest = JSONObject(zip.getInputStream(zip.getEntry("manifest.json")).readBytes().toString(Charsets.UTF_8))
                    val data = JSONObject(zip.getInputStream(zip.getEntry("data.json")).readBytes().toString(Charsets.UTF_8))
                    assertEquals(4, manifest.getInt("roomSchema")); assertEquals(4, data.getInt("roomSchema"))
                    assertEquals(s.uid, manifest.getString("ownerUid"))
                    assertEquals(reel, data.getJSONArray("reels").getJSONObject(0).getString("id"))
                    assertEquals(category, data.getJSONArray("categories").getJSONObject(0).getString("id"))
                    assertEquals(note, data.getJSONArray("notes").getJSONObject(0).getString("id"))
                    assertEquals(reel, data.getJSONArray("notes").getJSONObject(0).getString("reelId"))
                    assertEquals(category, data.getJSONArray("memberships").getJSONObject(0).getString("categoryId"))
                    assertEquals(reel, data.getJSONArray("memberships").getJSONObject(0).getString("reelId"))
                    assertEquals(reel, data.getJSONArray("aliases").getJSONObject(0).getString("reelId"))
                    assertFalse(data.toString().contains(ledger.mediaId)); assertFalse(data.toString().contains(ledger.relativeStorageKey))
                    assertFalse(manifest.toString().contains(ledger.mediaId)); assertFalse(manifest.toString().contains(ledger.relativeStorageKey))
                }
                val staging = File(context.cacheDir, "schema4-extract-$suffix").apply { check(mkdir()) }
                try {
                    val staged = PortableZipImportExtractor.validateAndExtract(archive, staging) { }
                    assertEquals(commitment.sha256, staged.zipSha256)
                    assertEquals(s.uid, staged.ownerUid)
                    assertEquals(before.portable, staged.dataFile.readText())
                } finally { staging.deleteRecursively() }
            }
            assertEquals(before, runtime.access(s) { PortableRoomProjection.read(s.db, s.uid) })
            assertEquals(rawBefore, rawRows())
            assertEquals(ledger, runtime.access(s) { s.db.mediaLedgerDao().find(s.uid, ledger.mediaId) })
        } finally { runtime.signOut(); runtime.shutdown() }
    }
}
