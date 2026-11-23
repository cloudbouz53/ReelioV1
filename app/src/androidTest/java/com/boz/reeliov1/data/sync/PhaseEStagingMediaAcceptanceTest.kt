package com.boz.reeliov1.data.sync

import android.util.Log
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.BuildConfig
import com.boz.reeliov1.data.auth.FirebaseAccount
import com.boz.reeliov1.data.local.LocalWriteStore
import com.boz.reeliov1.data.local.ReelEntity
import com.boz.reeliov1.data.local.ReelioDatabase
import com.boz.reeliov1.data.local.WriteResult
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.android.gms.tasks.Tasks
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Phase E — the media tier against the **deployed** staging Worker, not workerd on this machine.
 *
 * Every other media test either fakes the transport or runs against a local `wrangler dev`/Miniflare
 * instance. That proves the code agrees with itself; it does not prove that `reelio-r2-staging`,
 * `reelio-staging-media` and the real Firebase audience behind them accept a real device's real token.
 * This suite does the end-to-end thing and nothing else: real anonymous-free email account on
 * `reelio-staging`, real ID token, real HTTPS Worker origin from [BuildConfig.REELIO_WORKER_URL], real
 * R2 bucket.
 *
 * It fails closed. A build that is not the isolated staging one, or an origin that is not the staging
 * Worker, refuses to run rather than pointing a test at production.
 *
 * Run (isolated staging APK, deployed cloud, real bucket):
 *
 * ```
 * adb shell am instrument -w -e phaseEStaging true \
 *   -e class com.boz.reeliov1.data.sync.PhaseEStagingMediaAcceptanceTest \
 *   com.boz.reeliov1.validation.test/androidx.test.runner.AndroidJUnitRunner
 * adb logcat -d -s PhaseEStaging:I       # UPLOAD / DOWNLOAD / RETRY / DENY / PURGE / CLEANUP
 * ```
 */
@RunWith(AndroidJUnit4::class)
class PhaseEStagingMediaAcceptanceTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val root = File(context.noBackupFilesDir, "phase-e-media-${UUID.randomUUID()}").apply { mkdirs() }
    private lateinit var db: ReelioDatabase
    private lateinit var auth: FirebaseAuth
    private lateinit var account: FirebaseAccount
    private lateinit var uid: String
    private lateinit var transfer: R2Transfer
    private lateinit var channels: MediaChannels
    private lateinit var ownerEmail: String
    private var intruderEmail: String? = null
    private var origin: String = ""

    /** Objects this run put into the live bucket; [tearDown] removes every one of them. */
    private val uploaded = mutableListOf<R2ObjectKey>()

    @Before
    fun setUp(): Unit = runBlocking {
        assumeTrue(
            "explicit opt-in: this suite writes to the real reelio-staging-media bucket",
            args.getString("phaseEStaging") == "true"
        )
        // Fail closed on anything that is not the isolated staging artifact. These are not assertions a
        // caller can relax; a misconfigured build must not reach a bucket at all.
        check(BuildConfig.REELIO_STAGING_ISOLATED) { "NOT_THE_ISOLATED_STAGING_BUILD" }
        check(BuildConfig.FIREBASE_PROJECT_ID == "reelio-staging") {
            "refusing to run against project ${BuildConfig.FIREBASE_PROJECT_ID}"
        }
        origin = requireNotNull((WorkerClient.endpoint() as? WorkerEndpoint.Available)?.origin) {
            "no usable Worker origin in this build: ${WorkerClient.endpoint()}"
        }
        check(origin.startsWith("https://reelio-r2-staging.") && origin.endsWith(".workers.dev")) {
            "refusing to run against Worker origin $origin"
        }

        val app = FirebaseApp.getApps(context).firstOrNull { it.name == APP }
            ?: FirebaseApp.initializeApp(context, options(), APP)!!
        auth = FirebaseAuth.getInstance(app)
        account = FirebaseAccount.from(auth)
        db = Room.inMemoryDatabaseBuilder(context, ReelioDatabase::class.java).build()
        channels = MediaChannels(root)

        ownerEmail = "phase-e-owner-${UUID.randomUUID()}@example.test"
        uid = account.signUp(ownerEmail, PASSWORD)
        transfer = requireNotNull(WorkerClient.transfer(account)) { "WORKER_UNCONFIGURED" }
        evidence("ACCOUNT", "email=$ownerEmail", "uid=$uid", "worker=$origin", "project=${BuildConfig.FIREBASE_PROJECT_ID}")
    }

    @After
    fun tearDown(): Unit = runBlocking {
        if (!::ownerEmail.isInitialized) return@runBlocking
        // Deleting the objects is the point of the run being repeatable; a leak would slowly fill a real
        // bucket with test videos and make the next run's evidence ambiguous.
        runCatching { account.signIn(ownerEmail, PASSWORD) }
        for (key in uploaded.toList()) {
            val result = runCatching { transfer.delete(key) }.getOrNull()
            evidence("CLEANUP", "key=${key.value}", "delete=$result")
            val after = runCatching { transfer.get(key) }.getOrNull()
            if (after != R2Transfer.Result.Gone) Log.e(TAG, "CLEANUP FAILED key=${key.value} after=$after")
        }
        uploaded.clear()
        runCatching { channels.pendingAllScopes().forEach { channels.discard(R2ObjectKey.ownerScopeOf(uid), it.reelId) } }
        // Deleting the throwaway accounts keeps the real project from accumulating test identities.
        for (email in listOfNotNull(intruderEmail, ownerEmail)) {
            runCatching {
                auth.signOut()
                account.signIn(email, PASSWORD)
                auth.currentUser?.delete()?.let { Tasks.await(it, 30, TimeUnit.SECONDS) }
                evidence("CLEANUP", "account=$email", "deleted=true")
            }
        }
        runCatching { db.close() }
        runCatching { auth.signOut() }
        runCatching { root.deleteRecursively() }
    }

    // ---------------------------------------------------------------------------------------------

    /**
     * Upload, verify, download, re-hash. The digest appears three independent times: computed locally,
     * carried in the content-addressed object key, and recomputed from the bytes the Worker returned.
     */
    @Test
    fun realVideoAndThumbnailReachTheDeployedWorkerAndRoundTripByteIdentical(): Unit = runBlocking {
        val reelId = UUID.randomUUID().toString()
        val video = bytes(96 * 1024) { i -> (i * 31 % 251).toByte() }
        val thumb = bytes(6 * 1024) { i -> (i * 7 % 253).toByte() }
        seedReel(reelId)
        adopt(reelId, video, thumb)

        val report = MediaSync(db, uid, transfer, channels, log = { Log.i(TAG, "SYNC $it") }).cycle()
        evidence("UPLOAD", "reel=$reelId", "report=$report")

        assertEquals("no slot may fail: $report", 0, report.failed)
        assertEquals(0, report.skipped)
        assertEquals(2, report.verified)
        assertEquals(2, report.uploaded)

        val reel = requireNotNull(db.libraryDao().reel(uid, reelId))
        val videoKey = persistedKey(reel, "video").also { uploaded += it }
        val thumbKey = persistedKey(reel, "thumbnail").also { uploaded += it }
        // Content addressing is what makes the object key itself an integrity claim.
        assertEquals(
            "u/${R2ObjectKey.ownerScopeOf(uid)}/${MediaSlot.VIDEO.kind.wire}/${sha256(video)}.mp4",
            videoKey.value
        )
        assertEquals(
            "u/${R2ObjectKey.ownerScopeOf(uid)}/${MediaSlot.THUMBNAIL.kind.wire}/${sha256(thumb)}.jpg",
            thumbKey.value
        )
        assertEquals(MediaSlot.VIDEO.kind, videoKey.kind)
        assertEquals(MediaSlot.THUMBNAIL.kind, thumbKey.kind)
        assertTrue("the key must be owned by this account", videoKey.sameOwnerAs(uid) && thumbKey.sameOwnerAs(uid))

        for ((key, expected) in listOf(videoKey to video, thumbKey to thumb)) {
            val fetched = transfer.get(key, sha256(expected))
            assertTrue("expected Retrieved for ${key.value}, got $fetched", fetched is R2Transfer.Result.Retrieved)
            val downloaded = (fetched as R2Transfer.Result.Retrieved).bytes
            assertArrayEquals("bytes must be identical for ${key.value}", expected, downloaded)
            // The Worker's own declared digest must agree with a third, independent hash of what arrived.
            assertEquals("sha256 from the wire for ${key.value}", sha256(expected), sha256(downloaded))
            evidence("DOWNLOAD", "key=${key.value}", "sha256=${sha256(downloaded)}", "bytes=${downloaded.size}")
        }
        assertEquals("video/mp4", (transfer.get(videoKey, sha256(video)) as R2Transfer.Result.Retrieved).mime)
        assertEquals("image/jpeg", (transfer.get(thumbKey, sha256(thumb)) as R2Transfer.Result.Retrieved).mime)

        // A settled slot is never re-uploaded, on this device or after a restart of the pass.
        val second = MediaSync(db, uid, transfer, channels, log = {}).cycle()
        assertEquals(0, second.uploaded)
        assertEquals(0, second.failed)
    }

    /**
     * A real transient network failure, injected at the transport boundary the production path uses, and
     * served on the retry by the real deployed Worker. The local bytes must survive the failure: a lost
     * upload is a retry, never a lost video.
     */
    @Test
    fun aNetworkFailureKeepsTheBytesAndTheRealWorkerServesTheRetry(): Unit = runBlocking {
        val reelId = UUID.randomUUID().toString()
        val video = bytes(48 * 1024) { (it % 239).toByte() }
        seedReel(reelId)
        adopt(reelId, video, null)

        val offline = R2Transfer(
            origin,
            R2Transfer.TokenSource { account.idToken(forceRefresh = true) },
            R2Transfer.HttpTransport { request ->
                throw IOException("injected network failure for ${request.method} ${request.url}")
            },
            allowCleartext = false
        )
        val failed = MediaSync(db, uid, offline, channels, log = { Log.i(TAG, "RETRY $it") }).cycle()
        evidence("RETRY", "phase=offline", "report=$failed")

        assertEquals("nothing may reach the cloud while the network is down", 0, failed.uploaded)
        assertEquals(1, failed.failed)
        assertNull(
            "a failed upload must not publish a reference",
            persistedKeyOrNull(requireNotNull(db.libraryDao().reel(uid, reelId)), "video")
        )
        assertNotNull(
            "the adopted bytes must survive the failure, or the retry has nothing to send",
            channels.read(R2ObjectKey.ownerScopeOf(uid), reelId, MediaSlot.VIDEO)
        )

        // Same durable state, a transport that works: the retry must succeed without re-acquiring anything.
        val recovered = MediaSync(db, uid, transfer, channels, log = { Log.i(TAG, "RETRY $it") }).cycle()
        evidence("RETRY", "phase=recovered", "report=$recovered")
        assertEquals("retry must not fail: $recovered", 0, recovered.failed)
        assertEquals(1, recovered.uploaded)

        val key = persistedKey(requireNotNull(db.libraryDao().reel(uid, reelId)), "video").also { uploaded += it }
        assertArrayEquals(video, (transfer.get(key, sha256(video)) as R2Transfer.Result.Retrieved).bytes)
    }

    /**
     * Ownership is recomputed by the Worker from the verified token, so a foreign key is refused for read,
     * write and delete alike — and the refusal is permanent, not something a retry could wear down.
     */
    @Test
    fun anotherAccountIsRefusedReadWriteAndDeleteOfThisAccountsObject(): Unit = runBlocking {
        val reelId = UUID.randomUUID().toString()
        val video = bytes(8 * 1024) { (it % 197).toByte() }
        seedReel(reelId)
        adopt(reelId, video, null)
        assertEquals(1, MediaSync(db, uid, transfer, channels, log = {}).cycle().verified)
        val key = persistedKey(requireNotNull(db.libraryDao().reel(uid, reelId)), "video").also { uploaded += it }

        auth.signOut()
        val intruderEmail = "phase-e-intruder-${UUID.randomUUID()}@example.test"
        this@PhaseEStagingMediaAcceptanceTest.intruderEmail = intruderEmail
        val intruderUid = FirebaseAccount.from(auth).signUp(intruderEmail, PASSWORD)
        val intruderAccount = FirebaseAccount.from(auth)
        val intruder = requireNotNull(WorkerClient.transfer(intruderAccount))
        try {
            val read = intruder.get(key, sha256(video))
            assertTrue("the Worker must refuse a foreign read, got $read", read is R2Transfer.Result.Refused)
            assertEquals(403, (read as R2Transfer.Result.Refused).status)
            evidence("DENY", "op=get", "intruder=$intruderUid", "owner_key=${key.value}", "result=$read")

            // The client refuses a cross-owner key before it leaves the device. That is defence in depth,
            // not the boundary — so the boundary is tested by forging the request past the client.
            val clientSide = intruder.put(intruderUid, key, "video/mp4", video)
            assertEquals(R2Transfer.Result.Refused("CROSS_OWNER_KEY", 0), clientSide)
            val forged = WorkerHttpTransport().execute(
                R2Transfer.HttpRequest(
                    method = "PUT",
                    url = "$origin/${key.value}",
                    headers = mapOf(
                        "authorization" to "Bearer ${intruderAccount.idToken(forceRefresh = true)}",
                        "content-type" to "video/mp4",
                        "content-length" to video.size.toString(),
                        "x-reelio-sha256" to sha256(video)
                    ),
                    body = video
                )
            )
            assertEquals("a forged write past the client must still be refused", 403, forged.status)
            evidence("DENY", "op=forged_put", "intruder=$intruderUid", "status=${forged.status}")

            val delete = intruder.delete(key)
            assertTrue("the Worker must refuse a foreign delete, got $delete", delete is R2Transfer.Result.Refused)
            assertEquals(403, (delete as R2Transfer.Result.Refused).status)
            evidence("DENY", "op=delete", "intruder=$intruderUid", "result=$delete")
        } finally {
            auth.signOut()
        }

        // Switching back must find the object untouched by everything the intruder attempted.
        account.signIn(ownerEmail, PASSWORD)
        val restored = requireNotNull(WorkerClient.transfer(FirebaseAccount.from(auth)))
        assertArrayEquals(video, (restored.get(key, sha256(video)) as R2Transfer.Result.Retrieved).bytes)
        evidence("DENY", "op=verify_after", "owner=$uid", "key=${key.value}", "intact=true")
    }

    /**
     * Purge is the delete path, and after `docs/MEDIA_PURGE_RETENTION.md` it is an **opt-in** one: cloud
     * objects are destroyed only when this device can prove none of them is shared, the reference index
     * is complete, the row can still lose its reference, and every delete comes back confirmed.
     *
     * This suite opts in deliberately. It is the only place where that is defensible: the reel it purges
     * is the only one holding these bytes, on a throwaway staging account, with the real Worker answering
     * for the deletion. A second purge is then a no-op, because absence is the confirmed end state.
     */
    @Test
    fun purgeRemovesThisAccountsObjectFromTheRealBucket(): Unit = runBlocking {
        val reelId = UUID.randomUUID().toString()
        val video = bytes(4 * 1024) { (it % 181).toByte() }
        seedReel(reelId)
        adopt(reelId, video, null)
        assertEquals(1, MediaSync(db, uid, transfer, channels, log = {}).cycle().verified)
        val key = persistedKey(requireNotNull(db.libraryDao().reel(uid, reelId)), "video").also { uploaded += it }

        assertTrue("an opted-in, provably unshared purge must settle", MediaSync(db, uid, transfer, channels, remotePurgeEnabled = true, log = {}).purge(reelId).settled)
        evidence("PURGE", "reel=$reelId", "key=${key.value}")

        assertNull(
            "the local reference must be gone",
            persistedKeyOrNull(requireNotNull(db.libraryDao().reel(uid, reelId)), "video")
        )
        assertEquals("the object must be gone from R2", R2Transfer.Result.Gone, transfer.get(key, sha256(video)))
        assertNull("the local copy must be gone too", channels.read(R2ObjectKey.ownerScopeOf(uid), reelId, MediaSlot.VIDEO))
        uploaded.remove(key)

        assertTrue(MediaSync(db, uid, transfer, channels, remotePurgeEnabled = true, log = {}).purge(reelId).settled)
        assertEquals("purging twice is idempotent", R2Transfer.Result.Gone, transfer.get(key))
    }

    /** The real startup wiring must be what this suite exercised, not a test-only construction. */
    @Test
    fun theStartupSequenceBindsTheSameMediaChannelsThisSuiteUsed(): Unit = runBlocking {
        val wired = requireNotNull(com.boz.reeliov1.data.processing.ProcessingCompletionRouting.mediaChannels(context)) {
            "a ROOM build must expose the media channels the start-up sequence binds"
        }
        val report = MediaSync(db, uid, transfer, wired, log = {}).cycle()
        assertEquals(0, report.failed)
        // This used to assert `wired.pending().isEmpty()`, with the intent "nothing is stranded in the
        // durable root". `pending()` is documented as "slots this device still holds bytes for" — every
        // durable reel, not only unpublished ones — so that assertion only ever held on a pristine device
        // and failed here with 5,176 legitimate durable files once the emulator had stored media.
        // Distinct roots are now proven directly instead: bytes adopted into this suite's temporary
        // directory must be invisible to the directory the start-up sequence binds.
        val probe = UUID.randomUUID().toString()
        val scope = R2ObjectKey.ownerScopeOf(uid)
        val probeFile = File(context.cacheDir, "phase-e-probe-$probe.mp4").apply { writeBytes(bytes(1024) { (it % 97).toByte() }) }
        try {
            val adopted = channels.adopt(uid, probe, listOf(MediaSlot.VIDEO to LocalMediaFile(probeFile, "video/mp4")))
            assertTrue("adoption failed: $adopted", adopted is MediaAdoption.Stored)
            assertNotNull(
                "control: this suite's temporary root holds the probe",
                channels.read(scope, probe, MediaSlot.VIDEO)
            )
            assertNull(
                "the startup wiring must not bind this suite's temporary root",
                wired.read(scope, probe, MediaSlot.VIDEO)
            )
        } finally {
            channels.discard(scope, probe)
            probeFile.delete()
        }
        evidence("WIRING", "worker=$origin", "report=$report", "distinct_roots=true")
    }

    // ---------------------------------------------------------------------------------------------

    private suspend fun seedReel(reelId: String) {
        val reel = ReelEntity(
            id = reelId,
            userId = uid,
            platform = "INSTAGRAM",
            platformContentId = "e-$reelId",
            canonicalIdentity = "instagram:e-$reelId",
            contentType = "VIDEO",
            originalUrl = "https://www.instagram.com/reel/PHASEE1",
            canonicalUrl = "https://www.instagram.com/reel/PHASEE1",
            metadataJson = JSONObject().put("title", "Phase E reel").toString(),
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
        val result = LocalWriteStore(db).saveReel(uid, "phase-e-reel-$reelId", reel)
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

    private fun stage(name: String, bytes: ByteArray): File =
        File(File(root, "staging").apply { mkdirs() }, name).also { it.writeBytes(bytes) }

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

    /** Real staging project identifiers come from the build, never from this file. */
    private fun options() = FirebaseOptions.Builder()
        .setApplicationId(BuildConfig.FIREBASE_APPLICATION_ID)
        .setApiKey(BuildConfig.FIREBASE_API_KEY)
        .setProjectId(BuildConfig.FIREBASE_PROJECT_ID)
        .build()

    private fun evidence(kind: String, vararg fields: String) =
        Log.i(TAG, "$kind ${fields.joinToString(" ")}")

    private val args get() = InstrumentationRegistry.getArguments()

    private companion object {
        const val TAG = "PhaseEStaging"
        const val APP = "reelio-phase-e-staging"
        /** Throwaway staging credential. The account is created and deleted per run and owns nothing else. */
        const val PASSWORD = "Example-Test-Password-9428!"
        /** Requires a completed reel: both languages, a transcript and a completion time. */
        const val PROCESSING =
            """{"status":"completed","version":3,"groq_model":"m","started_at":"2026-01-01T00:00:00Z",""" +
                """"completed_at":"2026-01-01T00:01:00Z",""" +
                """"ar":{"explanation":"شرح","summary":"ملخص","key_points":["نقطة"],"tags":[]},""" +
                """"en":{"explanation":"why","summary":"sum","key_points":["point"],"tags":[]}}"""
    }
}
