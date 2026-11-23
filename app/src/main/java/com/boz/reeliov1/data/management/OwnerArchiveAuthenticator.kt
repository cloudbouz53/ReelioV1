package com.boz.reeliov1.data.management

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.boz.reeliov1.data.local.FirebaseSyncStore
import com.boz.reeliov1.data.local.LibraryRepositoryProvider
import com.boz.reeliov1.data.sync.AccountSession
import com.boz.reeliov1.data.sync.SyncRuntime
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Local owner authentication, not a publisher, ZIP verifier or cross-device proof.
 * Constructed exclusively from an existing runtime's verified ORIGINAL session. No auth startup.
 * A serialized UID/generation cannot construct this live handle.
 */
internal class OwnerArchiveAuthenticator private constructor(
    private val runtime: SyncRuntime,
    private val session: AccountSession,
    val evidence: ExportSessionEvidence,
    val bindingId: String,
    private val key: SecretKey
) {
    suspend fun authorize() = runtime.access(session) { Unit }

    /** runtime.access holds the original identity and a guarded Room transaction, including WAL. */
    internal suspend fun projectSnapshot(): PortableRoomProjection.Read = runtime.access(session) {
        PortableRoomProjection.read(session.db, session.uid)
    }

    /** Owner-scoped: the uid-keyed DAO returns only this owner's live reel, so a foreign id yields null. */
    internal suspend fun liveMediaJson(reelId: String): String? = runtime.access(session) {
        session.db.libraryDao().reel(session.uid, reelId)?.takeIf { it.deletedAtMs == null }?.mediaJson
    }

    internal suspend fun snapshotTag(identity: ExportJobIdentity, manifest: ByteArray): String = runtime.access(session) {
        check(identity.owner == evidence) { "STALE_EXPORT_SESSION" }
        val domain = "reelio.stage7c.private-snapshot.v1\u0000${identity.jobId}\u0000${identity.snapshotId}\u0000${bindingId}\u0000"
        mac(key, domain.toByteArray(Charsets.UTF_8) + manifest).hex()
    }

    /** Keep the original live session fence held through the durable local commit. */
    internal suspend fun <T> withJournalAuthority(block: () -> T): T = runtime.access(session) { block() }

    /** Authenticates a commitment only. Does not certify that the caller verified ZIP bytes. */
    suspend fun authenticate(identity: ExportJobIdentity, commitment: ExportArchiveCommitment): String =
        runtime.access(session) {
            check(identity.owner == evidence) { "STALE_EXPORT_SESSION" }
            requireBinding(identity, commitment)
            mac(key, ArchiveCommitmentEncoding.encode(identity, commitment)).hex()
        }

    /** Same verified owner can verify old evidence, but NEVER obtains old publication authority. */
    suspend fun verifyOwnerCommitment(identity: ExportJobIdentity, commitment: ExportArchiveCommitment, tag: String): Boolean =
        runtime.access(session) {
            requireBinding(identity, commitment)
            check(tag.matches(Regex("[0-9a-f]{64}"))) { "INVALID_ARCHIVE_AUTHENTICATION" }
            MessageDigest.isEqual(mac(key, ArchiveCommitmentEncoding.encode(identity, commitment)), tag.unhex())
        }

    /** Only for callers already inside withJournalAuthority; never a standalone authorization API. */
    internal fun verifyOwnerCommitmentBlocking(identity: ExportJobIdentity, commitment: ExportArchiveCommitment, tag: String): Boolean {
        requireBinding(identity, commitment)
        check(identity.owner == evidence && tag.matches(Regex("[0-9a-f]{64}")))
        return MessageDigest.isEqual(mac(key, ArchiveCommitmentEncoding.encode(identity, commitment)), tag.unhex())
    }

    private fun requireBinding(identity: ExportJobIdentity, commitment: ExportArchiveCommitment) {
        check(identity.owner.uid == evidence.uid && commitment.ownerEvidenceId == bindingId) { "ARCHIVE_OWNER_MISMATCH" }
    }

    companion object {
        // Single application process only; no provider I/O or long-lived transaction is involved.
        private val bootstrap = Mutex()
        /** Emulator runtimes keep their historical key domain; production binds to the Firebase project id. */
        private fun projectOf(runtime: SyncRuntime): String =
            EmulatorRuntimeLookup.projectOf(runtime) ?: com.boz.reeliov1.BuildConfig.FIREBASE_PROJECT_ID

        suspend fun capture(context: Context, runtime: SyncRuntime, session: AccountSession): OwnerArchiveAuthenticator =
            bootstrap.withLock {
                val project = projectOf(runtime)
                check(project.isNotBlank()) { "ARCHIVE_PROJECT_UNKNOWN" }
                runtime.access(session) {
                    val hash = MessageDigest.getInstance("SHA-256")
                        .digest("$project:${session.uid}".toByteArray(Charsets.UTF_8)).hex()
                    val parent = File(context.noBackupFilesDir, "stage7c-owner-keys")
                    check(parent.isDirectory || parent.mkdirs()) { "ARCHIVE_KEY_STORAGE_FAILURE" }
                    val root = File(parent, hash)
                    val alias = "reelio.stage7c.owner-hmac.v1.$hash"
                    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                    val existed = root.exists()
                    val marker = AtomicFile(File(root, "binding"))
                    val key: SecretKey
                    val binding: String
                    if (!existed) {
                        // A crash after this mkdir leaves ambiguous bootstrap evidence: fail closed.
                        check(!store.containsAlias(alias)) { "ARCHIVE_KEY_ASSOCIATION_MISSING" }
                        check(root.mkdir()) { "ARCHIVE_KEY_STORAGE_FAILURE" }
                        key = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore").run {
                            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                                .setDigests(KeyProperties.DIGEST_SHA256).setKeySize(256).build())
                            generateKey()
                        }
                        binding = UUID.randomUUID().toString()
                        val payload = bindingPayload(project, session.uid, binding)
                        val record = "$binding\n${mac(key, payload).hex()}\n".toByteArray(Charsets.UTF_8)
                        val stream = marker.startWrite()
                        try {
                            stream.write(record)
                            stream.fd.sync()
                            marker.finishWrite(stream)
                        } catch (failure: Throwable) {
                            marker.failWrite(stream)
                            throw failure
                        }
                    } else {
                        check(root.isDirectory && store.containsAlias(alias)) { "ARCHIVE_KEY_LOST" }
                        key = store.getKey(alias, null) as? SecretKey ?: error("ARCHIVE_KEY_LOST")
                        val record = marker.openRead().use { input ->
                            val bytes = input.readBytesBounded(256)
                            bytes.toString(Charsets.UTF_8)
                        }
                        val fields = record.split('\n')
                        check(fields.size == 3 && fields[2].isEmpty()) { "ARCHIVE_KEY_ASSOCIATION_INVALID" }
                        binding = fields[0]
                        check(UUID.fromString(binding).toString() == binding && fields[1].matches(Regex("[0-9a-f]{64}"))) {
                            "ARCHIVE_KEY_ASSOCIATION_INVALID"
                        }
                        check(MessageDigest.isEqual(mac(key, bindingPayload(project, session.uid, binding)), fields[1].unhex())) {
                            "ARCHIVE_KEY_ASSOCIATION_INVALID"
                        }
                    }
                    OwnerArchiveAuthenticator(runtime, session,
                        ExportSessionEvidence(session.uid, UUID.randomUUID().toString(), session.generation, FirebaseSyncStore.PROCESS),
                        binding, key)
                }
            }

        private fun bindingPayload(project: String, uid: String, binding: String): ByteArray {
            // Fixed domain and project; explicit field lengths avoid delimiter ambiguity in UID.
            val output = java.io.ByteArrayOutputStream()
            java.io.DataOutputStream(output).use { out ->
                for (value in listOf("reelio.stage7c.owner-key-association.v1", project, uid, binding)) {
                    val bytes = value.toByteArray(Charsets.UTF_8)
                    require(bytes.size in 1..4096)
                    out.writeInt(bytes.size)
                    out.write(bytes)
                }
            }
            return output.toByteArray()
        }

        private fun mac(key: SecretKey, bytes: ByteArray) = Mac.getInstance("HmacSHA256").run { init(key); doFinal(bytes) }
        private fun ByteArray.hex() = joinToString("") { "%02x".format(it.toInt() and 255) }
        private fun String.unhex() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        private fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(128)
            while (true) {
                val count = read(buffer)
                if (count == -1) break
                check(out.size() + count <= limit) { "ARCHIVE_KEY_ASSOCIATION_OVERSIZE" }
                out.write(buffer, 0, count)
            }
            return out.toByteArray()
        }
    }
}
