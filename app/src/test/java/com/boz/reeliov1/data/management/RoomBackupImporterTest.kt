package com.boz.reeliov1.data.management

import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.test.runTest
import com.boz.reeliov1.data.library.LinkDetection
import com.boz.reeliov1.data.library.LinkKind
import com.boz.reeliov1.data.library.LinkOrigin
import com.boz.reeliov1.data.library.RelatedLink
import com.boz.reeliov1.data.library.RelatedLinks
import com.boz.reeliov1.data.library.RelatedLinksCodec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RoomBackupImporterTest {
    @get:Rule val temp = TemporaryFolder()

    // ---------------------------------------------------------------- archive validation (4.1)

    private fun reelRow(id: String, video: String = "LOCAL:content-0", thumb: String = "LOCAL:content-1", deleted: Boolean = false) =
        JSONObject().put("id", id).put("platform", "YOUTUBE").put("platformContentId", id).put("canonicalIdentity", "youtube:$id")
            .put("contentType", "video").put("originalUrl", "https://www.youtube.com/watch?v=$id").put("canonicalUrl", "https://www.youtube.com/watch?v=$id")
            .put("metadata", JSONObject().put("title", "T $id")).put("transcript", JSONObject().put("text", "hello"))
            .put("content", JSONObject().put("status", "completed"))
            .put("media", JSONObject().put("video", video).put("thumbnail", thumb))
            .put("deletedAtMs", if (deleted) 5L else JSONObject.NULL)

    private fun data(vararg reels: JSONObject) = JSONObject().put("schema", 1).put("roomSchema", 4)
        .put("reels", JSONArray(reels.toList()))
        .put("categories", JSONArray().put(JSONObject().put("id", "C1").put("name", "Cat").put("deletedAtMs", JSONObject.NULL))
            .put(JSONObject().put("id", "C2").put("name", "Gone").put("deletedAtMs", 9L)))
        .put("notes", JSONArray().put(JSONObject().put("id", "N1").put("reelId", "R1").put("text", "n").put("deletedAtMs", JSONObject.NULL)))
        .put("memberships", JSONArray().put(JSONObject().put("reelId", "R1").put("categoryId", "C1").put("deletedAtMs", JSONObject.NULL)))

    /** Builds a real strict-layout archive: manifest, data.json, content-0 (video), content-1 (thumbnail). */
    private fun archive(version: Int = 1, data: JSONObject = data(reelRow("R1"))): File {
        val dir = temp.newFolder()
        fun entry(name: String, bytes: ByteArray): PortableZipBytes.Entry {
            val file = File(dir, name).also { it.writeBytes(bytes) }
            return PortableZipBytes.Entry(name, file, bytes.size.toLong(), PortableRoomProjection.digest(bytes))
        }
        val payload = listOf(entry("data.json", data.toString().toByteArray()),
            entry("content-0", byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112)), entry("content-1", byteArrayOf(-1, -40, -1)))
        val manifest = JSONObject().put("format", "reelio-room-portable").put("version", version).put("projectionSchema", 1)
            .put("roomSchema", 4).put("ownerUid", "u").put("jobId", "j").put("snapshotId", "s").put("archiveId", "a")
            .put("entries", JSONArray(payload.map { JSONObject().put("name", it.name).put("bytes", it.length).put("sha256", it.sha256) }))
            .toString().toByteArray()
        val zip = File(dir, "archive.zip")
        PortableZipBytes.build(zip, listOf(entry("manifest.json", manifest)) + payload) {}
        return zip
    }

    private fun read(zip: File) = RoomArchiveReader.read(zip, temp.newFolder())
    private fun issueOf(block: () -> Unit): DataIssue = try { block(); fail("expected rejection"); error("unreachable") }
        catch (failure: DataManagementException) { failure.issue }

    @Test fun validArchiveYieldsOnlyLiveRowsWithMedia() {
        val contents = read(archive(data = data(reelRow("R1"), reelRow("R2", deleted = true))))
        assertEquals(listOf("R1"), contents.reels.map { it.id })
        assertTrue(contents.reels.single().video!!.isFile && contents.reels.single().thumbnail!!.isFile)
        assertEquals(listOf("C1"), contents.categories.map { it.id })
        assertEquals(listOf("N1"), contents.notes.map { it.id })
        assertEquals(ArchiveMembership("R1", "C1"), contents.memberships.single())
    }

    @Test fun readerCarriesLinksWhenPresentAndNullWhenAbsent() {
        val links = JSONObject(RelatedLinksCodec.encode(RelatedLinks(LinkDetection.DONE)))
        val contents = read(archive(data = data(reelRow("R1").put("links", links), reelRow("R2"))))
        assertEquals("DONE", contents.reels.first { it.id == "R1" }.links!!.getString("detection"))
        assertEquals(null, contents.reels.first { it.id == "R2" }.links)
    }

    @Test fun tamperedArchiveIsInvalid() {
        val zip = archive()
        val bytes = zip.readBytes()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x55).toByte()
        zip.writeBytes(bytes)
        assertEquals(DataIssue.INVALID_BACKUP, issueOf { read(zip) })
    }

    @Test fun oversizeArchiveIsTooLargeBeforeAnythingIsRead() {
        val zip = temp.newFile("big.zip")
        RandomAccessFile(zip, "rw").use { it.setLength(256L * 1024 * 1024 + 1) }
        assertEquals(DataIssue.TOO_LARGE, issueOf { read(zip) })
    }

    @Test fun unsupportedVersionIsReportedAsSuch() {
        assertEquals(DataIssue.UNSUPPORTED_VERSION, issueOf { read(archive(version = 2)) })
    }

    @Test fun notAZipIsInvalid() {
        val file = temp.newFile("junk.zip").also { it.writeText("definitely not a zip file") }
        assertEquals(DataIssue.INVALID_BACKUP, issueOf { read(file) })
    }

    // ---------------------------------------------------------------- merge rules (4.2)

    private class FakePorts : ImportPorts {
        val reels = mutableMapOf<String, Presence>()
        val categories = mutableMapOf<String, Presence>()
        val notes = mutableMapOf<String, Presence>()
        var duplicateUrls = emptySet<String>()
        var failCommitFor = emptySet<String>()
        val staged = mutableMapOf<String, String>() // archive id -> id
        val createdCategories = mutableMapOf<String, String>()
        val memberships = mutableListOf<Pair<String, String>>()
        val addedNotes = mutableListOf<Triple<String, String, String>>()
        val restoredLinks = mutableListOf<Pair<String, RelatedLinks>>()
        var restoreLinksResult = true
        override suspend fun reelPresence(id: String) = reels[id] ?: Presence.ABSENT
        override suspend fun isDuplicate(reel: ArchiveReel) = reel.url in duplicateUrls
        var outcomes = emptyMap<String, StageOutcome>()
        override suspend fun stageReel(reel: ArchiveReel, id: String): StageOutcome {
            val outcome = outcomes[reel.id] ?: StageOutcome.Staged
            if (outcome == StageOutcome.Staged) staged[reel.id] = id
            return outcome
        }
        override suspend fun commitStaged() = staged.filterKeys { it !in failCommitFor }.values.toSet()
        override suspend fun categoryPresence(id: String) = categories[id] ?: Presence.ABSENT
        override suspend fun createCategory(id: String, name: String): Boolean { createdCategories[id] = name; return true }
        override suspend fun setCategory(reelId: String, categoryId: String): Boolean { memberships += reelId to categoryId; return true }
        override suspend fun notePresence(id: String) = notes[id] ?: Presence.ABSENT
        override suspend fun addNote(reelId: String, noteId: String, text: String): Boolean { addedNotes += Triple(reelId, noteId, text); return true }
        override suspend fun restoreLinks(reelId: String, links: RelatedLinks): Boolean { restoredLinks += reelId to links; return restoreLinksResult }
    }

    private fun contents(withVideo: Boolean = true): ArchiveContents {
        val file = File(temp.root, "v").also { it.writeBytes(byteArrayOf(1)) }
        fun reel(id: String) = ArchiveReel(id, "https://x/$id", "YOUTUBE", id, null, null, "video", JSONObject(), null, JSONObject(),
            if (withVideo) file else null, null)
        return ArchiveContents(listOf(reel("R1"), reel("R2")), listOf(ArchiveCategory("C1", "Cat")),
            listOf(ArchiveNote("N1", "R1", "note")), listOf(ArchiveMembership("R1", "C1")))
    }

    @Test fun importIntoEmptyLibraryRestoresEverything() = runTest {
        val ports = FakePorts()
        val summary = RoomBackupImporter(ports).import(contents())
        assertEquals(DataSummary("complete", imported = 2 + 1 + 1 + 1, skipped = 0, failed = 0), summary)
        assertEquals(mapOf("R1" to "R1", "R2" to "R2"), ports.staged)
        assertEquals(listOf("R1" to "C1"), ports.memberships)
        assertEquals(listOf(Triple("R1", "N1", "note")), ports.addedNotes)
    }

    @Test fun liveReelAndDuplicateAreSkippedAndNeverTouched() = runTest {
        val ports = FakePorts().apply { reels["R1"] = Presence.LIVE; duplicateUrls = setOf("https://x/R2") }
        val summary = RoomBackupImporter(ports).import(contents())
        assertEquals(2, summary.skipped)
        assertTrue("an existing reel must not be restaged", ports.staged.isEmpty())
        assertTrue("no membership or note is written for a skipped reel", ports.memberships.isEmpty() && ports.addedNotes.isEmpty())
    }

    @Test fun tombstonedIdsGetFreshIdentitiesAndDependantsFollow() = runTest {
        val ports = FakePorts().apply {
            reels["R1"] = Presence.TOMBSTONED; categories["C1"] = Presence.TOMBSTONED; notes["N1"] = Presence.LIVE
        }
        var counter = 0
        RoomBackupImporter(ports, newId = { "fresh-${++counter}" }).import(contents())
        val newReel = ports.staged.getValue("R1")
        assertTrue(newReel != "R1")
        val newCategory = ports.createdCategories.keys.single()
        assertTrue(newCategory != "C1")
        assertEquals(listOf(newReel to newCategory), ports.memberships)
        assertEquals(newReel, ports.addedNotes.single().first)
        assertTrue("a note whose id is taken also gets a fresh id", ports.addedNotes.single().second != "N1")
    }

    @Test fun restoreAfterClearBringsBackMembershipsAndNotes() = runTest {
        val ports = FakePorts().apply {
            reels["R1"] = Presence.TOMBSTONED; reels["R2"] = Presence.TOMBSTONED
            categories["C1"] = Presence.TOMBSTONED; notes["N1"] = Presence.TOMBSTONED
        }
        val summary = RoomBackupImporter(ports).import(contents())
        assertEquals(0, summary.failed)
        assertEquals(1, ports.memberships.size)
        assertEquals(1, ports.addedNotes.size)
    }

    @Test fun reelsWithoutVideoOrThatFailToCommitAreCountedAsFailed() = runTest {
        val noVideo = RoomBackupImporter(FakePorts()).import(contents(withVideo = false))
        assertEquals(2, noVideo.failed)
        val ports = FakePorts().apply { failCommitFor = setOf("R2") }
        val summary = RoomBackupImporter(ports).import(contents())
        assertEquals(1, summary.failed)
        assertTrue("R2's dependants are not written", ports.memberships.all { it.first == "R1" })
    }

    // ---------------------------------------------------------------- outcomes and diagnostics (1.1-1.3)

    private val logged = mutableListOf<String>()
    private fun importer(ports: ImportPorts) = RoomBackupImporter(ports, log = ImportLog { logged += it })

    @Test fun everyRejectionReasonIsCountedAsDamagedAndLogged() = runTest {
        for (reason in ImportReason.entries.filter { it != ImportReason.MISSING_VIDEO && it != ImportReason.NOT_COMMITTED && it != ImportReason.LINKS_NOT_RESTORED }) {
            logged.clear()
            val ports = FakePorts().apply { outcomes = mapOf("R2" to StageOutcome.Rejected(reason)) }
            val summary = importer(ports).import(contents())
            assertEquals(reason.name, 1, summary.damaged)
            assertEquals(0, summary.missingVideo)
            assertEquals(listOf("reason=${reason.name} item=${ImportLog.opaque("R2")}"), logged)
            assertTrue("a rejected reel is never given dependants", ports.memberships.all { it.first == "R1" })
        }
    }

    @Test fun missingVideoIsSeparateFromDamaged() = runTest {
        val fromArchive = importer(FakePorts()).import(contents(withVideo = false))
        assertEquals(DataSummary("complete", imported = 2, failed = 2, missingVideo = 2), fromArchive.copy(imported = 2))
        val fromPort = importer(FakePorts().apply { outcomes = mapOf("R1" to StageOutcome.MissingVideo) }).import(contents())
        assertEquals(1, fromPort.missingVideo)
        assertEquals(0, fromPort.damaged)
    }

    @Test fun uncommittedReelIsDamagedWithNotCommittedReason() = runTest {
        val summary = importer(FakePorts().apply { failCommitFor = setOf("R2") }).import(contents())
        assertEquals(1, summary.damaged)
        assertTrue(logged.single().startsWith("reason=NOT_COMMITTED item="))
    }

    @Test fun legacyFieldsMirrorTheNewCounts() = runTest {
        val ports = FakePorts().apply { reels["R1"] = Presence.LIVE; outcomes = mapOf("R2" to StageOutcome.Rejected(ImportReason.STORE_FAILED)) }
        val summary = importer(ports).import(contents())
        assertEquals(1, summary.alreadyPresent)
        assertEquals(summary.alreadyPresent, summary.skipped)
        assertEquals(summary.missingVideo + summary.damaged, summary.failed)
    }

    @Test fun logLinesCarryOnlyCodesAndOpaqueIds() = runTest {
        val ports = FakePorts().apply { outcomes = mapOf("R1" to StageOutcome.Rejected(ImportReason.OWNER_REJECTED)) }
        importer(ports).import(contents(withVideo = false))
        importer(ports).import(contents())
        val pattern = Regex("reason=[A-Z_]+ item=[0-9a-f-]+|step=[A-Z_]+")
        assertTrue(logged.isNotEmpty())
        assertTrue(logged.toString(), logged.all { pattern.matches(it) })
        assertTrue("an id that is not a UUID is replaced by a digest", logged.none { it.contains("R1") || it.contains("https") })
        ImportLog { logged += it }.stopped("AUTH")
        assertEquals("step=AUTH", logged.last())
    }

    // ---------------------------------------------------------------- related links (fix-backup-related-links)

    private val keptLinks = RelatedLinks(LinkDetection.DONE, listOf(
        RelatedLink("l1", "https://github.com/x/y", LinkKind.GITHUB, LinkOrigin.DETECTED, 1L),
        RelatedLink("l2", "https://example.com/a", LinkKind.WEBSITE, LinkOrigin.USER, 2L),
    ))

    private fun withLinks(links: JSONObject?, id: String = "R1"): ArchiveContents {
        val base = contents()
        return base.copy(reels = base.reels.map { if (it.id == id) it.copy(links = links) else it })
    }

    @Test fun linksAreRestoredAfterCommitKeyedByTheNewReelId() = runTest {
        val ports = FakePorts().apply { reels["R1"] = Presence.TOMBSTONED }
        importer(ports).import(withLinks(JSONObject(RelatedLinksCodec.encode(keptLinks))))
        val freshId = ports.staged.getValue("R1")
        assertTrue(freshId != "R1")
        assertEquals(listOf(freshId to keptLinks), ports.restoredLinks)
    }

    @Test fun noRestoreCallWhenLinksAreAbsentOrEmptyNotRun() = runTest {
        val absent = FakePorts().also { importer(it).import(contents()) }
        assertTrue(absent.restoredLinks.isEmpty())
        val malformed = FakePorts().also { importer(it).import(withLinks(JSONObject().put("detection", 1))) }
        assertTrue(malformed.restoredLinks.isEmpty())
    }

    @Test fun invalidLinkItemsAreDroppedAndTheRestWithTheReelStay() = runTest {
        val json = JSONObject(RelatedLinksCodec.encode(keptLinks))
        json.getJSONArray("items").put(JSONObject().put("id", "bad").put("url", "javascript:alert(1)")
            .put("kind", "OTHER").put("origin", "USER").put("createdAtMs", 3L))
        val ports = FakePorts()
        val summary = importer(ports).import(withLinks(json))
        assertEquals(keptLinks, ports.restoredLinks.single().second)
        assertEquals(0, summary.damaged)
    }

    @Test fun failedLinkRestoreKeepsCountsAndLogsOnlyACode() = runTest {
        val ok = importer(FakePorts()).import(withLinks(JSONObject(RelatedLinksCodec.encode(keptLinks))))
        logged.clear()
        val ports = FakePorts().apply { restoreLinksResult = false }
        val failed = importer(ports).import(withLinks(JSONObject(RelatedLinksCodec.encode(keptLinks))))
        assertEquals(ok, failed)
        assertEquals(listOf("reason=LINKS_NOT_RESTORED item=${ImportLog.opaque("R1")}"), logged)
    }
}
