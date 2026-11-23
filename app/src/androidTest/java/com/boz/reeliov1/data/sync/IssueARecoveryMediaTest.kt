package com.boz.reeliov1.data.sync

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.RecoveryActionEntity
import com.boz.reeliov1.data.local.RecoveryActionStates
import com.boz.reeliov1.data.local.RecoveryAliasPolicies
import com.boz.reeliov1.data.local.RecoveryCodecs
import com.boz.reeliov1.data.local.RecoveryReviewEntity
import com.boz.reeliov1.data.local.RecoveryReviewStatuses
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.SyncStates
import com.boz.reeliov1.data.local.WriteResult
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/**
 * Phase I T05 — verified preparation before the atomic clone.
 *
 * Bytes are copied into the *target's* independent channel directory, hashed after the copy, and
 * pinned against cleanup. Remote-only references are reused only after a verified read; a missing,
 * foreign or tampered object blocks with a durable reason and retains every original byte.
 */
@RunWith(AndroidJUnit4::class)
class IssueARecoveryMediaTest {
    private lateinit var db: ReelioDatabase
    private lateinit var store: FirebaseSyncStore
    private lateinit var root: File
    private lateinit var channels: MediaChannels
    private lateinit var recovery: KnowledgeConflictRecovery
    private val uid = "uid-recovery-media"
    private val reelId = "6f1c1f7e-0000-4000-8000-000000000301"

    @Before
    fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ReelioDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        store = FirebaseSyncStore(db, uid, "generation-1")
        store.activate()
        root = File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir, "recovery-media-" + UUID.randomUUID())
        channels = MediaChannels(root)
        recovery = KnowledgeConflictRecovery(db, store)
    }

    @After
    fun tearDown() {
        db.close()
        root.deleteRecursively()
    }

    @Test
    fun offlineCopyWithLocalContentUsesIndependentFiles() = runBlocking {
        seedReel()
        val video = ByteArray(2048) { (it % 251).toByte() }
        adoptSource(MediaSlot.VIDEO to video)
        val (reviewId, actionId) = reviewAndReserve()

        val result = preparation().prepare(reviewId, actionId)

        val prepared = result as RecoveryContentPreparation.PreparationResult.Prepared
        assertEquals(1, prepared.content.media.count { it.provenance == "LOCAL_COPY" && it.slot == "video" })
        val source = File(sourceDirectory(), "video.bin")
        val target = File(targetDirectory(prepared.content.targetReelId), "video.bin")
        assertTrue("source bytes must remain", source.isFile)
        assertTrue("the copy must be an independent target file", target.isFile)
        assertTrue(source.readBytes().contentEquals(target.readBytes()))
        assertEquals(actionIdState(actionId), RecoveryActionStates.PREPARED)
    }

    @Test
    fun partialAdoptCannotCompleteRecovery() = runBlocking {
        seedReel()
        // A channel file whose declared MIME is not allowed for video: adopt must skip it, and a
        // Stored result with skipped slots is not full success.
        val directory = sourceDirectory()
        directory.mkdirs()
        val bytes = ByteArray(64) { 7 }
        File(directory, "video.bin").writeBytes(bytes)
        File(directory, "media.json").writeText(
            JSONObject().put("video", JSONObject().put("mime", "application/pdf").put("sha256", sha256HexOf(bytes)).put("sizeBytes", bytes.size)).toString()
        )
        val (reviewId, actionId) = reviewAndReserve()

        val result = preparation().prepare(reviewId, actionId)

        assertEquals(RecoveryContentPreparation.PreparationResult.Blocked("PARTIAL_MEDIA_COPY"), result)
        val action = requireNotNull(db.recoveryDao().action(uid, actionId))
        assertEquals(RecoveryActionStates.BLOCKED, action.state)
        assertEquals("PARTIAL_MEDIA_COPY", action.errorCode)
        assertEquals("the source bytes stay on the device", 64, File(sourceDirectory(), "video.bin").length().toInt())
        assertNotNull("the review is retained", db.recoveryDao().review(uid, reviewId))
    }

    @Test
    fun missingOverflowBlocksAndRetainsEvidence() = runBlocking {
        val bytes = ByteArray(128) { 3 }
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, sha256HexOf(bytes), "video/mp4").value
        seedReel(mediaJson = mediaJsonWith(key, "video/mp4", bytes))
        val (reviewId, actionId) = reviewAndReserve()

        val result = preparation(transfer = null).prepare(reviewId, actionId)

        assertEquals(RecoveryContentPreparation.PreparationResult.Blocked("CONTENT_NOT_ON_DEVICE"), result)
        val action = requireNotNull(db.recoveryDao().action(uid, actionId))
        assertEquals(RecoveryActionStates.BLOCKED, action.state)
        assertEquals("CONTENT_NOT_ON_DEVICE", action.errorCode)
        assertNotNull(db.recoveryDao().review(uid, reviewId))
        assertFalse(targetDirectory(action.targetReelId).exists())
    }

    @Test
    fun foreignKeyRejectedBeforeRead() = runBlocking {
        val bytes = ByteArray(128) { 5 }
        val foreignKey = R2ObjectKey.allocate("another-owner", R2ObjectKey.Kind.VIDEO, sha256HexOf(bytes), "video/mp4").value
        seedReel(mediaJson = mediaJsonWith(foreignKey, "video/mp4", bytes))
        val (reviewId, actionId) = reviewAndReserve()
        val transport = R2Transfer(
            "https://worker.test",
            R2Transfer.TokenSource { "token" },
            R2Transfer.HttpTransport { error("a foreign key must never be read") }
        )

        val result = preparation(transfer = transport).prepare(reviewId, actionId)

        assertEquals(RecoveryContentPreparation.PreparationResult.Blocked("CROSS_OWNER_OBJECT_REFERENCE"), result)
    }

    @Test
    fun sharedCloudObjectNeverDeleted() = runBlocking {
        val bytes = ByteArray(256) { (it % 97).toByte() }
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, sha256HexOf(bytes), "video/mp4").value
        seedReel(mediaJson = mediaJsonWith(key, "video/mp4", bytes))
        val (reviewId, actionId) = reviewAndReserve()
        val http = RecordingHttp { request ->
            R2Transfer.HttpResponse(
                status = 200,
                headers = mapOf("x-reelio-sha256" to sha256HexOf(bytes), "content-type" to "video/mp4"),
                body = bytes
            )
        }

        val result = preparation(transfer = R2Transfer("https://worker.test", R2Transfer.TokenSource { "token" }, http))
            .prepare(reviewId, actionId)

        val prepared = result as RecoveryContentPreparation.PreparationResult.Prepared
        val shared = prepared.content.media.single { it.slot == "video" }
        assertEquals("SHARED_CLOUD", shared.provenance)
        assertEquals(key, shared.objectKey)
        assertEquals(listOf("GET"), http.methods)
        assertEquals("no cloud object may be deleted by preparation", 0, http.methods.count { it == "DELETE" })
    }

    @Test
    fun cleanupCannotDiscardPreparedTarget() = runBlocking {
        seedReel()
        adoptSource(MediaSlot.VIDEO to ByteArray(512) { 1 })
        val (reviewId, actionId) = reviewAndReserve()
        val prepared = preparation().prepare(reviewId, actionId) as RecoveryContentPreparation.PreparationResult.Prepared
        // The target row deliberately does not exist yet; only the durable action pins its directory.
        db.libraryDao().purgeReel(reelId)
        val media = MediaSync(db, uid, unconfiguredTransfer(), channels)

        val report = media.cycle()

        assertTrue("the prepared target directory must survive cleanup",
            File(targetDirectory(prepared.content.targetReelId), "video.bin").isFile)
        assertTrue(report.reasons.contains("MEDIA_RECOVERY_PINNED"))
        assertTrue(report.skipped >= 1)
    }

    @Test
    fun restartReusesPreparationAndDetectsTampering() = runBlocking {
        seedReel()
        adoptSource(MediaSlot.VIDEO to ByteArray(700) { (it % 13).toByte() })
        val (reviewId, actionId) = reviewAndReserve()
        val first = preparation().prepare(reviewId, actionId) as RecoveryContentPreparation.PreparationResult.Prepared
        val target = File(targetDirectory(first.content.targetReelId), "video.bin")
        assertTrue(target.isFile)

        // A repeated preparation reuses the same reserved target identity and files.
        val second = preparation().prepare(reviewId, actionId) as RecoveryContentPreparation.PreparationResult.Prepared
        assertEquals(first.content.targetReelId, second.content.targetReelId)
        assertTrue(target.isFile)

        // Tamper with the target bytes without changing the length: the next verification must fail.
        val original = target.readBytes()
        target.writeBytes(original.copyOf().also { it[0] = (it[0] + 1).toByte() })
        val third = preparation().prepare(reviewId, actionId)
        assertEquals(RecoveryContentPreparation.PreparationResult.Blocked("CONTENT_DIGEST_MISMATCH"), third)
        assertEquals(RecoveryActionStates.BLOCKED, requireNotNull(db.recoveryDao().action(uid, actionId)).state)
    }

    @Test
    fun livePinnedSourceIsNotUploadedOrForgotten() = runBlocking {
        seedReel()
        val bytes = ByteArray(1024) { (it % 31).toByte() }
        adoptSource(MediaSlot.VIDEO to bytes)
        // An open review and a prepared action pin this source; uploading would commit a new
        // media reference and forget the local bytes, making the review stale for no reason.
        reviewAndReserve()
        val http = RecordingHttp { R2Transfer.HttpResponse(status = 503) }
        val transport = R2Transfer("https://worker.test", R2Transfer.TokenSource { "token" }, http)

        val report = MediaSync(db, uid, transport, channels).cycle()

        assertTrue("expected the pin reason, got ${report.reasons}", report.reasons.contains("MEDIA_RECOVERY_PINNED"))
        assertEquals("a pinned source must not reach the transport", 0, http.methods.size)
        assertTrue("the pinned local bytes must remain", File(sourceDirectory(), "video.bin").isFile)
        assertFalse("no reference may be committed while the review pins the source",
            db.libraryDao().reel(uid, reelId)!!.mediaJson.contains("persistent"))
    }

    @Test
    fun reviewCreatedDuringUploadPreventsReferenceCommit() = runBlocking {
        seedReel()
        val bytes = ByteArray(512) { (it % 17).toByte() }
        adoptSource(MediaSlot.VIDEO to bytes)
        val digest = sha256HexOf(bytes)
        val http = object : R2Transfer.HttpTransport {
            override suspend fun execute(request: R2Transfer.HttpRequest): R2Transfer.HttpResponse {
                // A review becomes durable after the pre-upload pin check but before the reference
                // commit. The commit transaction must observe it and refuse, without forgetting bytes.
                if (request.method == "PUT") insertOpenReview()
                return R2Transfer.HttpResponse(
                    status = 200,
                    headers = mapOf("x-reelio-sha256" to digest, "content-type" to "video/mp4"),
                    body = bytes
                )
            }
        }
        val transport = R2Transfer("https://worker.test", R2Transfer.TokenSource { "token" }, http)

        val report = MediaSync(db, uid, transport, channels).cycle()

        assertTrue("expected a pinned refusal, got ${report.reasons}",
            report.reasons.any { it.startsWith("video:") && it.contains("MEDIA_RECOVERY_PINNED") })
        assertFalse("the race must not commit a reference",
            db.libraryDao().reel(uid, reelId)!!.mediaJson.contains("persistent"))
        assertTrue("the source bytes must survive the refused commit", File(sourceDirectory(), "video.bin").isFile)
    }

    @Test
    fun purgeRetainsPinnedSourceObjects() = runBlocking {
        val bytes = ByteArray(128) { 9 }
        val key = R2ObjectKey.allocate(uid, R2ObjectKey.Kind.VIDEO, sha256HexOf(bytes), "video/mp4").value
        seedReel(mediaJson = mediaJsonWith(key, "video/mp4", bytes))
        reviewAndReserve()
        db.openHelper.writableDatabase.execSQL(
            "UPDATE reel SET deletedAtMs = 1 WHERE userId = ? AND id = ?", arrayOf(uid, reelId)
        )
        val http = RecordingHttp { R2Transfer.HttpResponse(status = 200) }
        val transport = R2Transfer("https://worker.test", R2Transfer.TokenSource { "token" }, http)

        val report = MediaSync(db, uid, transport, channels, remotePurgeEnabled = true).purge(reelId)

        assertTrue("expected the pin reason, got ${report.reasons}", report.reasons.contains("MEDIA_RECOVERY_PINNED"))
        assertEquals("a pinned source object must never be deleted", 0, http.methods.count { it == "DELETE" })
        assertTrue("the persisted reference stays durable",
            db.libraryDao().reel(uid, reelId)!!.mediaJson.contains("persistent"))
    }

    private suspend fun insertOpenReview(source: String = reelId) {
        val bytes = "{}".toByteArray(Charsets.UTF_8)
        db.recoveryDao().insertReview(
            RecoveryReviewEntity(
                userId = uid,
                reviewId = "race-review-" + UUID.randomUUID(),
                sourceReelId = source,
                status = RecoveryReviewStatuses.OPEN,
                conflictKeysJson = "[]",
                sourceToken = sha256HexOf(bytes),
                contentBlob = bytes,
                codec = RecoveryCodecs.PLAIN,
                decodedDigest = sha256HexOf(bytes),
                decodedBytes = bytes.size.toLong(),
                availabilityJson = "{}",
                createdAtMs = 1,
                updatedAtMs = 1
            )
        )
    }

    @Test
    fun pinnedHeadOfQueueCannotStarveUnpinnedMedia() = runBlocking {
        val pinnedIds = (1..4).map { "00000000-0000-4000-8000-00000000010$it" }
        val targetId = "ffffffff-0000-4000-8000-000000000999"
        val local = LocalWriteStore(db)
        pinnedIds.forEachIndexed { index, id ->
            assertTrue(local.saveReel(uid, "save-pinned-$index", reel("""{"thumbnail":null,"video":null}""").copy(
                id = id, platformContentId = "PIN$index",
                originalUrl = "https://www.instagram.com/reel/PIN$index",
                canonicalUrl = "https://www.instagram.com/reel/PIN$index"
            )) is WriteResult.Applied)
            File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir, "pin-$index.bin")
                .writeBytes(ByteArray(64) { (it + index).toByte() })
            assertTrue(channels.adopt(uid, id, listOf(
                MediaSlot.VIDEO to LocalMediaFile(
                    File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir, "pin-$index.bin"),
                    "video/mp4"
                )
            )) is MediaAdoption.Stored)
            insertOpenReview(id)
        }
        assertTrue(local.saveReel(uid, "save-target", reel("""{"thumbnail":null,"video":null}""").copy(
            id = targetId, platformContentId = "TARGET",
            originalUrl = "https://www.instagram.com/reel/TARGET",
            canonicalUrl = "https://www.instagram.com/reel/TARGET"
        )) is WriteResult.Applied)
        val targetBytes = ByteArray(256) { (it % 19).toByte() }
        val targetDigest = sha256HexOf(targetBytes)
        val targetSource = File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir, "target.bin")
            .apply { writeBytes(targetBytes) }
        assertEquals(MediaAdoption.Stored(1, emptyList()), channels.adopt(uid, targetId, listOf(
            MediaSlot.VIDEO to LocalMediaFile(targetSource, "video/mp4")
        )))
        val http = RecordingHttp { request ->
            if (request.method == "GET") {
                R2Transfer.HttpResponse(
                    status = 200,
                    headers = mapOf("x-reelio-sha256" to targetDigest, "content-type" to "video/mp4"),
                    body = targetBytes
                )
            } else {
                R2Transfer.HttpResponse(200)
            }
        }

        val report = MediaSync(
            db, uid, R2Transfer("https://worker.test", R2Transfer.TokenSource { "token" }, http), channels
        ).cycle(limit = 4)

        assertTrue("the pinned head reports its reason: ${report.reasons}",
            report.reasons.contains("MEDIA_RECOVERY_PINNED"))
        assertTrue("an unpinned reel behind four pins must still upload: $report",
            report.verified >= 1)
        assertEquals("exactly the one workable slot is uploaded", 1, http.methods.count { it == "PUT" })
        assertTrue("the target carries a persisted reference",
            db.libraryDao().reel(uid, targetId)!!.mediaJson.contains("persistent"))
        assertTrue("pinned bytes stay on device",
            File(File(File(root, R2ObjectKey.ownerScopeOf(uid)), pinnedIds.first()), "video.bin").isFile)
    }

    @Test
    fun archivedSourceIsRetainedWithoutRepeatedUpload() = runBlocking {
        seedReel()
        adoptSource(MediaSlot.VIDEO to ByteArray(128) { (it % 23).toByte() })
        db.recoveryDao().insertAction(
            RecoveryActionEntity(
                userId = uid, actionId = "archived-action", reviewId = "archived-review",
                sourceReelId = reelId, targetReelId = "6f1c1f7e-0000-4000-8000-0000000003ff",
                noteIdMapJson = "{}", aliasPolicy = RecoveryAliasPolicies.REQUIRE_AVAILABLE,
                preparationManifestJson = "{}", state = RecoveryActionStates.ACKED,
                errorCode = null, createdAtMs = 1, updatedAtMs = 1
            )
        )
        val http = RecordingHttp { error("an archived source must not be uploaded") }

        val report = MediaSync(
            db, uid, R2Transfer("https://worker.test", R2Transfer.TokenSource { "token" }, http), channels
        ).cycle()

        assertTrue("the archived source is reported: ${report.reasons}",
            report.reasons.contains("MEDIA_RECOVERY_SOURCE_ARCHIVED"))
        assertEquals("no upload may be attempted for an archived source", 0, http.methods.size)
        assertTrue("the archived source's bytes are retained", File(sourceDirectory(), "video.bin").isFile)
    }

    // ------------------------------------------------------------------ fixture

    private fun preparation(transfer: R2Transfer? = null) =
        RecoveryContentPreparation(db, store, channels, transfer)

    private suspend fun seedReel(mediaJson: String = """{"thumbnail":null,"video":null}""") {
        val local = LocalWriteStore(db)
        assertTrue(local.saveReel(uid, "save", reel(mediaJson)) is WriteResult.Applied)
        assertTrue(local.addNote(uid, "add-note", NoteEntity(
            "6f1c1f7e-0000-4000-8000-000000000302", reelId, uid, "a recoverable note", 1_700_000_000_000L,
            1_700_000_000_000L, null, SyncStates.PENDING, 0, 1
        )) is WriteResult.Applied)
    }

    private suspend fun reviewAndReserve(): Pair<String, String> {
        val review = recovery.review(reelId)
        val actionId = UUID.randomUUID().toString()
        val reserved = recovery.reserve(review.reviewId, actionId, RecoveryAliasPolicy.REQUIRE_AVAILABLE)
        assertTrue("expected reservation, got $reserved", reserved is ReservationResult.Reserved)
        return review.reviewId to actionId
    }

    private suspend fun actionIdState(actionId: String): String =
        requireNotNull(db.recoveryDao().action(uid, actionId)).state

    private fun adoptSource(slot: Pair<MediaSlot, ByteArray>): MediaAdoption {
        val file = File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir, "src-" + UUID.randomUUID() + ".bin")
        file.writeBytes(slot.second)
        return channels.adopt(uid, reelId, listOf(slot.first to LocalMediaFile(file, "video/mp4")))
    }

    private fun sourceDirectory() = File(File(root, R2ObjectKey.ownerScopeOf(uid)), reelId)
    private fun targetDirectory(targetReelId: String) = File(File(root, R2ObjectKey.ownerScopeOf(uid)), targetReelId)

    private fun mediaJsonWith(key: String, mime: String, bytes: ByteArray): String {
        val persistent = JSONObject()
            .put("storage", "r2").put("bucket", "primary").put("object_key", key)
            .put("mime_type", mime).put("size_bytes", bytes.size)
            .put("persisted_at", "2026-01-01T00:00:00Z")
            .put("sha256", sha256HexOf(bytes))
        val entry = JSONObject().put("state", "persisted")
            .put("source_url", JSONObject.NULL).put("source_expires_at", JSONObject.NULL)
            .put("persistent", persistent)
        return JSONObject().put("thumbnail", JSONObject.NULL).put("video", entry).toString()
    }

    private fun unconfiguredTransfer() = R2Transfer(
        "https://worker.invalid",
        R2Transfer.TokenSource { null },
        R2Transfer.HttpTransport { R2Transfer.HttpResponse(status = 503) }
    )

    private class RecordingHttp(
        private val respond: (R2Transfer.HttpRequest) -> R2Transfer.HttpResponse
    ) : R2Transfer.HttpTransport {
        val methods = mutableListOf<String>()
        override suspend fun execute(request: R2Transfer.HttpRequest): R2Transfer.HttpResponse {
            methods += request.method
            return respond(request)
        }
    }

    private fun reel(mediaJson: String) = ReelEntity(
        id = reelId, userId = uid, platform = "INSTAGRAM", platformContentId = "ABC123",
        canonicalIdentity = "instagram:ABC123", contentType = "VIDEO",
        originalUrl = "https://www.instagram.com/reel/ABC123", canonicalUrl = "https://www.instagram.com/reel/ABC123",
        metadataJson = """{"title":"Recover me"}""", mediaJson = mediaJson,
        transcriptJson = """{"text":"a transcript","segments":[]}""",
        processingJson = """{"status":"completed","version":1,"completed_at":"2026-01-01T00:00:00Z","ar":{"summary":"summary","explanation":"why","key_points":["point"]},"en":{"summary":"summary","explanation":"why","key_points":["point"]}}""",
        schemaVersion = 1, revision = 1, createdAtMs = 1_700_000_000_000L, updatedAtMs = 1_700_000_000_000L,
        deletedAtMs = null, syncState = SyncStates.PENDING, remoteVersion = 0, baseRemoteVersion = 0
    )
}
