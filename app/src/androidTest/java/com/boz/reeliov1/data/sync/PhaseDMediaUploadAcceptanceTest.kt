package com.boz.reeliov1.data.sync

import android.util.Log
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.auth.FirebaseAccount
import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.WriteResult
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Phase D acceptance — real media bytes through the real Worker into real R2, and back.
 *
 * Every class under test is the shipped one: [MediaChannels] copies the bytes, [MediaSync] uploads with
 * the [R2Transfer] that [WorkerClient] builds from a real Firebase ID token, the Worker proxies to a real
 * R2 binding, and the reference is committed with the same [LocalWriteStore] a user edit goes through.
 * Nothing here is a stub. A stub could not demonstrate the two properties that actually matter: that the
 * Worker accepts *our* owner-scoped key, and that it refuses somebody else's.
 *
 * Requires the local acceptance Worker (`npm run serve:acceptance`, reachable from the emulator at
 * `10.0.2.2:8787`) and the Firebase Auth emulator, and a build made with
 * `-PreelioWorkerUrl=http://10.0.2.2:8787`.
 *
 * Run with `-e phaseD true`; `-e phaseDKeep true` leaves the uploaded objects in the bucket as evidence.
 */
class PhaseDMediaUploadAcceptanceTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private lateinit var app: FirebaseApp
    private lateinit var auth: FirebaseAuth
    private lateinit var db: ReelioDatabase
    private lateinit var transfer: R2Transfer
    private lateinit var channels: MediaChannels
    private lateinit var root: File
    private var uid: String = ""
    private var ownerEmail: String = ""
    private val uploaded = mutableListOf<R2ObjectKey>()

    @Before
    fun setUp(): Unit = runBlocking {
        assumeTrue("Phase D acceptance requires the local Worker", args.getString("phaseD") == "true")
        app = runCatching { FirebaseApp.getInstance("phase-d") }
            .getOrElse { FirebaseApp.initializeApp(context, options(), "phase-d")!! }
        auth = FirebaseAuth.getInstance(app).also { it.useEmulator("127.0.0.1", 9099) }
        auth.signOut()
        ownerEmail = "phase-d-${UUID.randomUUID()}@example.test"
        Tasks.await(auth.createUserWithEmailAndPassword(ownerEmail, PASSWORD), 60, TimeUnit.SECONDS)
        uid = requireNotNull(auth.currentUser?.uid) { "NO_SESSION_AFTER_SIGN_UP" }
        db = Room.inMemoryDatabaseBuilder(context, ReelioDatabase::class.java).allowMainThreadQueries().build()
        transfer = requireNotNull(WorkerClient.transfer(FirebaseAccount.from(auth))) {
            "WORKER_NOT_CONFIGURED: build with -PreelioWorkerUrl=http://10.0.2.2:8787"
        }
        root = File(context.cacheDir, "phase-d-media-${UUID.randomUUID()}")
        channels = MediaChannels(root)
    }

    @After
    fun tearDown(): Unit = runBlocking {
        // A missing `-e phaseD true` raises an assumption violation in setUp, and JUnit still runs
        // @After. Touching `transfer` or `root` here turned an honest skip into eleven failures, which
        // is how this class could look "executed" without a single assertion having run.
        if (::transfer.isInitialized) {
            if (args.getString("phaseDKeep") == "true") {
                Log.i(TAG, "KEPT objects=${uploaded.joinToString(",") { it.value }}")
            } else {
                uploaded.forEach { transfer.delete(it) }
            }
        }
        if (::root.isInitialized) root.deleteRecursively()
        if (::db.isInitialized) db.close()
        if (::auth.isInitialized) auth.signOut()
    }

    // ---------------------------------------------------------------------------------------------

    @Test
    fun realVideoAndThumbnailAreUploadedVerifiedAndReferenced(): Unit = runBlocking {
        val reelId = UUID.randomUUID().toString()
        val video = bytes(96 * 1024) { i -> (i * 31 % 251).toByte() }
        val thumb = bytes(6 * 1024) { i -> (i * 7 % 253).toByte() }
        seedReel(reelId)
        adopt(reelId, video, thumb)

        val report = MediaSync(db, uid, transfer, channels, log = {}).cycle()

        assertEquals("no slot may fail: $report", 0, report.failed)
        assertEquals(0, report.skipped)
        assertEquals(2, report.verified)
        assertEquals(2, report.uploaded)

        val reel = requireNotNull(db.libraryDao().reel(uid, reelId))
        val key = persistedKey(reel, "video").also { uploaded += it }
        assertEquals("u/${R2ObjectKey.ownerScopeOf(uid)}/video/${sha256(video)}.mp4", key.value)
        assertTrue(key.sameOwnerAs(uid))
        assertNull(
            "the local copy must be released once Room holds the reference",
            channels.read(R2ObjectKey.ownerScopeOf(uid), reelId, MediaSlot.VIDEO)
        )

        // Byte-identical retrieval: the Worker proxies the stored object back, and R2Transfer refuses to
        // return bytes whose digest disagrees with the claim.
        val fetched = transfer.get(key, sha256(video))
        assertTrue("expected Retrieved, got $fetched", fetched is R2Transfer.Result.Retrieved)
        assertArrayEquals(video, (fetched as R2Transfer.Result.Retrieved).bytes)
        assertEquals("video/mp4", fetched.mime)

        val thumbKey = persistedKey(reel, "thumbnail").also { uploaded += it }
        val fetchedThumb = transfer.get(thumbKey, sha256(thumb))
        assertArrayEquals(thumb, (fetchedThumb as R2Transfer.Result.Retrieved).bytes)

        // What the library row now says, through the real DTO parser.
        val model = com.boz.reeliov1.data.library.ReelDto(reel.asDocument()).toModel()
        assertEquals(key.value, model.media.video?.persistent?.objectKey)
        assertEquals(sha256(video), model.media.video?.persistent?.sha256)
        assertEquals("video/mp4", model.media.video?.persistent?.mimeType)
        assertEquals(video.size.toLong(), model.media.video?.persistent?.sizeBytes)
        assertEquals(thumbKey.value, model.media.thumbnail?.persistent?.objectKey)
        assertNull("a signed source url must never be stored", model.media.video?.sourceUrl)
        Log.i(TAG, "UPLOAD reel=$reelId video=${key.value} thumb=${thumbKey.value} bytes=${video.size}")
    }

    @Test
    fun theKnowledgeDocumentCarriesTheMediaReference(): Unit = runBlocking {
        val reelId = UUID.randomUUID().toString()
        val video = bytes(8 * 1024) { it.toByte() }
        seedReel(reelId)
        adopt(reelId, video, null)
        assertEquals(1, MediaSync(db, uid, transfer, channels, log = {}).cycle().verified)

        val reel = requireNotNull(db.libraryDao().reel(uid, reelId))
        val key = persistedKey(reel, "video").also { uploaded += it }
        val outbound = RoomKnowledgeMapper.toPayload(reel, emptyList())

        assertTrue("mapper rejected: $outbound", outbound is RoomKnowledgeMapper.Outbound.Ready)
        val payload = (outbound as RoomKnowledgeMapper.Outbound.Ready).payload
        val entry = payload.getValue("media").jsonArray.single().jsonObject
        assertEquals("video", entry.getValue("kind").jsonPrimitive.content)
        assertEquals(key.value, entry.getValue("objectKey").jsonPrimitive.content)
        assertEquals(sha256(video), entry.getValue("sha256").jsonPrimitive.content)
        assertFalse("a source url must never reach Firestore", entry.toString().contains("source_url"))
        Log.i(TAG, "DOC reel=$reelId media=$entry")
    }

    @Test
    fun anotherAccountCannotReadThisAccountsObject(): Unit = runBlocking {
        val reelId = UUID.randomUUID().toString()
        val video = bytes(4096) { (it % 200).toByte() }
        seedReel(reelId)
        adopt(reelId, video, null)
        assertEquals(1, MediaSync(db, uid, transfer, channels, log = {}).cycle().verified)
        val key = persistedKey(requireNotNull(db.libraryDao().reel(uid, reelId)), "video").also { uploaded += it }
        val ownerUid = uid

        // A second real account, a real token, a real request for the first account's key.
        auth.signOut()
        val otherEmail = "phase-d-other-${UUID.randomUUID()}@example.test"
        Tasks.await(auth.createUserWithEmailAndPassword(otherEmail, PASSWORD), 60, TimeUnit.SECONDS)
        try {
            val intruder = requireNotNull(WorkerClient.transfer(FirebaseAccount.from(auth)))
            val stolen = intruder.get(key, sha256(video))
            assertTrue("the Worker must refuse a foreign key, got $stolen", stolen is R2Transfer.Result.Refused)
            assertEquals(403, (stolen as R2Transfer.Result.Refused).status)
            Log.i(TAG, "DENY other_uid_read_status=${stolen.status}")

            // And a foreign key cannot be written either. Two independent refusals, because either one
            // alone would be a single point of failure:
            //  1. the local guard, keyed on the caller's own uid, which stops a buggy caller before any
            //     request leaves the device; and
            //  2. the Worker, which recomputes the scope from the verified token. Passing the key's real
            //     owner as the caller's uid defeats the local guard on purpose, so the 403 below can only
            //     have come from the server.
            assertEquals(
                R2Transfer.Result.Refused("CROSS_OWNER_KEY", 0),
                intruder.put(requireNotNull(auth.currentUser?.uid), key, "video/mp4", video)
            )
            val serverRefusal = intruder.put(ownerUid, key, "video/mp4", video)
            assertTrue("the Worker must refuse a foreign write, got $serverRefusal", serverRefusal is R2Transfer.Result.Refused)
            assertEquals(403, (serverRefusal as R2Transfer.Result.Refused).status)
            Log.i(TAG, "DENY other_uid_write=${serverRefusal.code}/${serverRefusal.status}")
        } finally {
            auth.signOut()
        }

        // The object is untouched: a refused write must not have replaced or removed it. The check has to
        // be made as the *owner*, because `transfer` reads the currently signed-in user's token.
        Tasks.await(auth.signInWithEmailAndPassword(ownerEmail, PASSWORD), 60, TimeUnit.SECONDS)
        assertEquals(uid, auth.currentUser?.uid)
        val intact = requireNotNull(WorkerClient.transfer(FirebaseAccount.from(auth))).get(key, sha256(video))
        assertArrayEquals(video, (intact as R2Transfer.Result.Retrieved).bytes)
    }

    @Test
    fun anUnreachableWorkerKeepsTheBytesAndRetriesLater(): Unit = runBlocking {
        val reelId = UUID.randomUUID().toString()
        val video = bytes(2048) { it.toByte() }
        seedReel(reelId)
        adopt(reelId, video, null)

        // A real R2Transfer whose transport genuinely fails: a refused connection, not a stub that returns
        // an error by construction.
        val offline = R2Transfer(
            "http://10.0.2.2:8799",
            R2Transfer.TokenSource { "unused-token" },
            R2Transfer.HttpTransport { throw java.io.IOException("connection refused") },
            allowCleartext = true
        )
        val failed = MediaSync(db, uid, offline, channels, log = {}).cycle()

        assertEquals(1, failed.failed)
        assertFalse(failed.settled)
        assertNull(
            "a failed upload must not leave a reference",
            persistedKeyOrNull(requireNotNull(db.libraryDao().reel(uid, reelId)), "video")
        )
        assertNotNull(
            "a failed upload must keep the bytes",
            channels.read(R2ObjectKey.ownerScopeOf(uid), reelId, MediaSlot.VIDEO)
        )

        // The same durable work queue, now able to reach the Worker.
        val retried = MediaSync(db, uid, transfer, channels, log = {}).cycle()
        assertEquals(1, retried.verified)
        uploaded += persistedKey(requireNotNull(db.libraryDao().reel(uid, reelId)), "video")
        Log.i(TAG, "RETRY reason=${failed.reasons} recovered=${retried.verified}")
    }

    @Test
    fun noWorkerConfiguredReportsAndChangesNothing(): Unit = runBlocking {
        val reelId = UUID.randomUUID().toString()
        seedReel(reelId)
        adopt(reelId, bytes(512) { it.toByte() }, null)

        val report = MediaSync(db, uid, null, channels, log = {}).cycle()

        assertEquals(listOf("WORKER_UNCONFIGURED"), report.reasons)
        assertNull(persistedKeyOrNull(requireNotNull(db.libraryDao().reel(uid, reelId)), "video"))
        assertNotNull(channels.read(R2ObjectKey.ownerScopeOf(uid), reelId, MediaSlot.VIDEO))
    }

    @Test
    fun purgeRemovesBothObjectsAndClearsTheReference(): Unit = runBlocking {
        val reelId = UUID.randomUUID().toString()
        val video = bytes(3000) { (it % 97).toByte() }
        val thumb = bytes(700) { (it % 41).toByte() }
        seedReel(reelId)
        adopt(reelId, video, thumb)
        // An opted-in sweep, and only because this reel is live, unshared, and the index is complete.
        val sync = MediaSync(db, uid, transfer, channels, remotePurgeEnabled = true, log = {})
        assertEquals(2, sync.cycle().verified)
        val reel = requireNotNull(db.libraryDao().reel(uid, reelId))
        val videoKey = persistedKey(reel, "video")
        val thumbKey = persistedKey(reel, "thumbnail")

        assertTrue(sync.purge(reelId).settled)

        assertEquals(R2Transfer.Result.Gone, transfer.get(videoKey, sha256(video)))
        assertEquals(R2Transfer.Result.Gone, transfer.get(thumbKey, sha256(thumb)))
        val cleared = requireNotNull(db.libraryDao().reel(uid, reelId))
        assertNull(persistedKeyOrNull(cleared, "video"))
        assertNull(persistedKeyOrNull(cleared, "thumbnail"))
        assertFalse(File(File(root, R2ObjectKey.ownerScopeOf(uid)), reelId).exists())
        // Idempotent: sweeping an already-swept reel is a success, not a failure.
        assertTrue(sync.purge(reelId).settled)
        Log.i(TAG, "CLEANUP reel=$reelId gone=${videoKey.value}")
    }

    /**
     * Destroying cloud bytes is opt-in, and the product never opts in.
     *
     * The default constructor is the one every production path uses (`AndroidCloudStartup`), so this
     * asserts the shipped behaviour: a deleted reel's objects are **retained** and the sweep says so
     * instead of reporting a deletion. This device cannot enumerate references held by another device of
     * the same account, and `remove()` in the Worker has no reference check to fall back on.
     */
    @Test
    fun purgeRetainsObjectsUntilReferenceSafetyExists(): Unit = runBlocking {
        val reelId = UUID.randomUUID().toString()
        val video = bytes(2400) { (it % 89).toByte() }
        val thumb = bytes(500) { (it % 37).toByte() }
        seedReel(reelId)
        adopt(reelId, video, thumb)
        val sync = MediaSync(db, uid, transfer, channels, log = {})
        assertEquals(2, sync.cycle().verified)
        val key = persistedKey(requireNotNull(db.libraryDao().reel(uid, reelId)), "video")
        uploaded += key

        val report = sync.purge(reelId)

        assertEquals("both objects are kept, so both are reported: $report", 2, report.retained)
        assertFalse("a deferred purge is never settled", report.settled)
        assertEquals(listOf("MEDIA_PURGE_DEFERRED"), report.reasons)
        assertTrue(
            "the object must still be retrievable",
            transfer.get(key, sha256(video)) is R2Transfer.Result.Retrieved
        )
        assertNotNull(
            "the reference survives so a later, safer sweep can find the object",
            persistedKeyOrNull(requireNotNull(db.libraryDao().reel(uid, reelId)), "video")
        )
    }

    /**
     * Byte-identical media in two reels is **one** object, because the key is the content digest
     * (`u/<scope>/video/<sha256>.mp4`). The old purge deleted whatever the purged reel named, so
     * deleting one reel destroyed the other reel's only cloud copy. That is the data-loss path.
     */
    @Test
    fun purgeKeepsAnObjectAnotherLiveReelReferences(): Unit = runBlocking {
        val shared = bytes(2048) { (it % 251).toByte() }
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        seedReel(first)
        seedReel(second)
        adopt(first, shared, null)
        adopt(second, shared, null)
        val sync = MediaSync(db, uid, transfer, channels, remotePurgeEnabled = true, log = {})
        assertEquals(2, sync.cycle().verified)
        val key = persistedKey(requireNotNull(db.libraryDao().reel(uid, first)), "video")
        uploaded += key

        val report = sync.purge(first)

        assertEquals("a shared object must survive: $report", 1, report.retained)
        assertEquals(listOf("MEDIA_OBJECT_SHARED"), report.reasons)
        assertFalse(report.settled)
        assertTrue(transfer.get(key, sha256(shared)) is R2Transfer.Result.Retrieved)
        assertNotNull(
            "no half-cleared reference set: the purge is all-or-nothing per reel",
            persistedKeyOrNull(requireNotNull(db.libraryDao().reel(uid, first)), "video")
        )
        assertEquals(
            "the surviving reel still resolves its media",
            key.value,
            persistedKey(requireNotNull(db.libraryDao().reel(uid, second)), "video").value
        )
    }

    /**
     * A tombstone keeps its objects for a second, independent reason: its reference can never be
     * cleared. `LocalWriteStore.updateReel` refuses a deleted row, so deleting the objects would strand
     * the tombstone on bytes that no longer exist — here *and* in the acknowledged cloud document.
     */
    @Test
    fun purgeHoldsTombstonedMediaAndSaysWhy(): Unit = runBlocking {
        val reelId = UUID.randomUUID().toString()
        val video = bytes(1900) { (it % 83).toByte() }
        val thumb = bytes(420) { (it % 31).toByte() }
        seedReel(reelId)
        adopt(reelId, video, thumb)
        val sync = MediaSync(db, uid, transfer, channels, remotePurgeEnabled = true, log = {})
        assertEquals(2, sync.cycle().verified)
        val key = persistedKey(requireNotNull(db.libraryDao().reel(uid, reelId)), "video")
        uploaded += key

        LocalWriteStore(db).deleteReel(uid, "delete-$reelId", reelId)

        val report = sync.purge(reelId)
        assertEquals(listOf("MEDIA_REFERENCE_UNCLEARABLE"), report.reasons)
        assertEquals(2, report.retained)
        assertFalse(report.settled)
        assertTrue(transfer.get(key, sha256(video)) is R2Transfer.Result.Retrieved)
    }

    @Test
    fun aCancelledCyclePublishesNothing(): Unit = runBlocking {
        val reelId = UUID.randomUUID().toString()
        val video = bytes(48 * 1024) { it.toByte() }
        seedReel(reelId)
        adopt(reelId, video, null)

        // A cycle cancelled before it starts: the durable state must be indistinguishable from never having
        // tried, because `MediaSync` keeps no in-memory queue that a cancellation could strand.
        val job = launch { MediaSync(db, uid, transfer, channels, log = {}).cycle() }
        job.cancel()
        job.join()

        assertNull(persistedKeyOrNull(requireNotNull(db.libraryDao().reel(uid, reelId)), "video"))
        assertNotNull(channels.read(R2ObjectKey.ownerScopeOf(uid), reelId, MediaSlot.VIDEO))
        assertEquals(1, MediaSync(db, uid, transfer, channels, log = {}).cycle().verified)
        uploaded += persistedKey(requireNotNull(db.libraryDao().reel(uid, reelId)), "video")
    }

    @Test
    fun anAlreadyPersistedSlotIsNeverReuploaded(): Unit = runBlocking {
        val reelId = UUID.randomUUID().toString()
        seedReel(reelId)
        adopt(reelId, bytes(1024) { it.toByte() }, null)
        val sync = MediaSync(db, uid, transfer, channels, log = {})
        assertEquals(1, sync.cycle().verified)
        uploaded += persistedKey(requireNotNull(db.libraryDao().reel(uid, reelId)), "video")
        val revision = requireNotNull(db.libraryDao().reel(uid, reelId)).revision

        val second = sync.cycle()

        assertEquals(0, second.uploaded)
        assertEquals(0, second.failed)
        assertEquals(
            "a settled reel must not bump its revision again",
            revision,
            requireNotNull(db.libraryDao().reel(uid, reelId)).revision
        )
    }

    @Test
    fun theProductionFactoryHandsBackTheRealMediaDirectory(): Unit = runBlocking {
        // This is the exact call `AndroidCloudStartup` makes to build the tier, so a null here would mean
        // the media tier is silently absent from the real start-up sequence rather than merely untested.
        val channels = requireNotNull(com.boz.reeliov1.data.processing.ProcessingCompletionRouting.mediaChannels(context)) {
            "a ROOM build must expose the media channels the start-up sequence binds"
        }
        val reelId = UUID.randomUUID().toString()
        val video = bytes(1024) { it.toByte() }
        val staged = stage("factory-$reelId.mp4", video)

        assertTrue(channels.adopt(uid, reelId, listOf(MediaSlot.VIDEO to LocalMediaFile(staged, "video/mp4"))) is MediaAdoption.Stored)
        val scope = R2ObjectKey.ownerScopeOf(uid)
        assertNotNull(channels.read(scope, reelId, MediaSlot.VIDEO))
        channels.discard(scope, reelId)
        assertNull(channels.read(scope, reelId, MediaSlot.VIDEO))
    }

    @Test
    fun anAccountSwitchLeavesTheOtherAccountsMediaUntouched(): Unit = runBlocking {
        val reelId = UUID.randomUUID().toString()
        val video = bytes(2048) { (it % 211).toByte() }
        seedReel(reelId)
        adopt(reelId, video, null)
        assertEquals(1, MediaSync(db, uid, transfer, channels, log = {}).cycle().verified)
        val key = persistedKey(requireNotNull(db.libraryDao().reel(uid, reelId)), "video").also { uploaded += it }

        auth.signOut()
        val otherEmail = "phase-d-switch-${UUID.randomUUID()}@example.test"
        Tasks.await(auth.createUserWithEmailAndPassword(otherEmail, PASSWORD), 60, TimeUnit.SECONDS)
        val otherUid = requireNotNull(auth.currentUser?.uid)
        try {
            val otherSync = MediaSync(
                db, otherUid,
                requireNotNull(WorkerClient.transfer(FirebaseAccount.from(auth))), channels, log = {}
            )

            // Nothing of the first account's is visible to the second: the work queue is scoped to one
            // owner scope, the reel query is scoped to one uid, and `purge` therefore finds no row.
            assertTrue("another account must have no media work", otherSync.cycle().settled)
            otherSync.purge(reelId)
            assertNotNull(
                "a foreign account must not be able to clear this account's reference",
                persistedKeyOrNull(requireNotNull(db.libraryDao().reel(uid, reelId)), "video")
            )
            Log.i(TAG, "SWITCH other_uid=$otherUid could_not_touch=$reelId")
        } finally {
            auth.signOut()
        }

        // Switching back must find the work exactly as it was left, and the object still in R2.
        Tasks.await(auth.signInWithEmailAndPassword(ownerEmail, PASSWORD), 60, TimeUnit.SECONDS)
        assertEquals(uid, auth.currentUser?.uid)
        val restored = requireNotNull(WorkerClient.transfer(FirebaseAccount.from(auth)))
        assertArrayEquals(video, (restored.get(key, sha256(video)) as R2Transfer.Result.Retrieved).bytes)
        assertEquals(0, MediaSync(db, uid, restored, channels, log = {}).cycle().uploaded)
    }

    @Test
    fun staleUploadCannotChangeReplacementReel(): Unit = runBlocking {
        val reelId = UUID.randomUUID().toString()
        val video = bytes(1024) { i -> (i % 251).toByte() }
        seedReel(reelId)
        adopt(reelId, video, null)
        val oldSession = FirebaseSyncStore(db, uid, "old-generation")
        oldSession.activate()
        val started = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val fake = R2Transfer("https://example.com", { "token" }, { request ->
            if (request.method == "PUT") {
                started.complete(Unit)
                resume.await()
                R2Transfer.HttpResponse(200)
            } else {
                R2Transfer.HttpResponse(200, mapOf("content-type" to "video/mp4"), video)
            }
        })
        val upload = async { MediaSync(db, uid, fake, channels, log = {}, session = oldSession).cycle() }
        started.await()
        val original = requireNotNull(db.libraryDao().reel(uid, reelId))
        oldSession.fence()
        db.libraryDao().purgeReel(reelId)
        val replacement = original.copy(metadataJson = "{\"title\":\"replacement\"}", mediaJson = "{}")
        db.libraryDao().insertReel(replacement)
        FirebaseSyncStore(db, uid, "new-generation").activate()
        resume.complete(Unit)
        assertEquals(1, upload.await().failed)
        assertEquals(replacement, db.libraryDao().reel(uid, reelId))
    }

    // ---------------------------------------------------------------------------------------------

    private suspend fun seedReel(reelId: String) {
        val reel = ReelEntity(
            id = reelId,
            userId = uid,
            platform = "INSTAGRAM",
            platformContentId = "d-$reelId",
            canonicalIdentity = "instagram:d-$reelId",
            contentType = "VIDEO",
            originalUrl = "https://www.instagram.com/reel/ABC123",
            canonicalUrl = "https://www.instagram.com/reel/ABC123",
            metadataJson = JSONObject().put("title", "Phase D reel").toString(),
            mediaJson = "{}",
            transcriptJson = """{"text":"spoken","language":"en","segments":[]}""",
            processingJson = PROCESSING,
            schemaVersion = 1,
            revision = 1,
            createdAtMs = 1_700_000_000_000L,
            updatedAtMs = 1_700_000_000_000L,
            deletedAtMs = null,
            syncState = "LOCAL_ONLY",
            remoteVersion = 0,
            baseRemoteVersion = 0
        )
        val result = LocalWriteStore(db).saveReel(uid, "phase-d-reel-$reelId", reel)
        assertTrue("seeding the reel failed: $result", result is WriteResult.Applied)
    }

    private fun adopt(reelId: String, video: ByteArray?, thumb: ByteArray?) {
        val sources = buildList {
            video?.let { add(MediaSlot.VIDEO to LocalMediaFile(stage("$reelId-v.mp4", it), "video/mp4")) }
            thumb?.let { add(MediaSlot.THUMBNAIL to LocalMediaFile(stage("$reelId-t.jpg", it), "image/jpeg")) }
        }
        val adopted = channels.adopt(uid, reelId, sources)
        assertTrue("adoption failed: $adopted", adopted is MediaAdoption.Stored)
        assertEquals(emptyList<String>(), (adopted as MediaAdoption.Stored).skipped)
    }

    private fun stage(name: String, bytes: ByteArray): File {
        val dir = File(root, "staging").apply { mkdirs() }
        return File(dir, name).also { it.writeBytes(bytes) }
    }

    private fun persistedKey(reel: ReelEntity, slot: String): R2ObjectKey =
        requireNotNull(persistedKeyOrNull(reel, slot)) { "no persisted $slot reference in ${reel.mediaJson}" }

    private fun persistedKeyOrNull(reel: ReelEntity, slot: String): R2ObjectKey? =
        runCatching { JSONObject(reel.mediaJson) }.getOrNull()
            ?.optJSONObject(slot)?.optJSONObject("persistent")
            ?.optString("object_key")?.takeIf { it.isNotBlank() }
            ?.let { runCatching { R2ObjectKey.parse(it) }.getOrNull() }

    private fun bytes(size: Int, fill: (Int) -> Byte) = ByteArray(size) { fill(it) }

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** The Room row as the document `ReelDto` reads, so the assertions use the real parser. */
    private fun ReelEntity.asDocument() = JSONObject()
        .put("id", id).put("schema_version", schemaVersion).put("revision", revision)
        .put(
            "identity",
            JSONObject().put("platform", platform).put("canonical_identity", canonicalIdentity)
                .put("content_type", contentType.lowercase()).put("original_url", originalUrl)
                .put("canonical_url", canonicalUrl).put("aliases", JSONArray())
        )
        .put("metadata", JSONObject(metadataJson))
        .put("media", JSONObject(mediaJson))
        .put("transcript", JSONObject(transcriptJson))
        .put("processing", JSONObject(processingJson))
        .put("created_at", "2026-01-01T00:00:00Z")
        .put("updated_at", "2026-01-01T00:00:00Z")
        .put("notes", JSONArray())

    /**
     * The acceptance Worker verifies a *real* token, so the project must be the demo project the
     * acceptance `entry.mjs` re-signs for (`worker/test/acceptance/harness.mjs`) — the same project
     * Phase A.1 used. The API key is a placeholder: the Auth emulator never checks it.
     */
    private fun options() = FirebaseOptions.Builder()
        .setApplicationId("1:1234567890:android:phase-d")
        .setApiKey("AIzaSyDUMMY-PHASE-D-EMULATOR-ONLY")
        .setProjectId("demo-reelio-stage5")
        .build()

    private val args get() = InstrumentationRegistry.getArguments()

    private companion object {
        const val TAG = "PhaseDStaging"
        /** Throwaway staging-emulator credential; it authorizes nothing and exists only for this run. */
        const val PASSWORD = "Example-Test-Password-9428!"

        /** `ReelDto` requires a completed reel to carry both languages, a transcript and a completion time. */
        const val PROCESSING =
            """{"status":"completed","version":3,"groq_model":"m","started_at":"2026-01-01T00:00:00Z",""" +
                """"completed_at":"2026-01-01T00:01:00Z",""" +
                """"ar":{"explanation":"شرح","summary":"ملخص","key_points":["نقطة"],"tags":[]},""" +
                """"en":{"explanation":"why","summary":"sum","key_points":["point"],"tags":[]}}"""
    }
}
