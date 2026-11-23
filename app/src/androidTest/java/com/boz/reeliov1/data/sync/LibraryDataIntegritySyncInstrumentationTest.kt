package com.boz.reeliov1.data.sync

import android.app.Application
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.local.LibraryRepositoryProvider
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Direct production-transport convergence for the category-deletion dependency (DI-07, C5/X05).
 *
 * The decisive claim — "a category deletion must not become a durable CONFLICT merely because the
 * membership detach has not reached Firestore yet" — cannot be proven by a fake transport or by the
 * emulator acceptance service's own cascade. These cases drive the real [FirestoreSyncTransport]
 * against the demo Firestore emulator with the repository's rules loaded, so the reference pre-check,
 * the transaction and the receipt are the production ones.
 */
@RunWith(AndroidJUnit4::class)
class LibraryDataIntegritySyncInstrumentationTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    private fun reelPayload(id: String) = buildJsonObject {
        put("title", "Integrity $id")
        put("originalUrl", "https://example.invalid/$id")
        put("platform", "other")
    }

    private fun membershipPayload(reelId: String, categoryId: String?) = buildJsonObject {
        put("reelId", reelId)
        put("categoryId", categoryId?.let(::JsonPrimitive) ?: JsonNull)
    }

    private fun envelope(operationId: String, type: String, id: String, kind: String, base: Long, payload: JsonObject) =
        buildJsonObject {
            put("operationId", operationId)
            put("schemaVersion", 1)
            put("entityType", type)
            put("entityId", id)
            put("kind", kind)
            put("baseRevision", base)
            put("payload", payload)
        }.toString()

    private fun deleteEnvelope(operationId: String, type: String, id: String, base: Long) =
        envelope(operationId, type, id, "DELETE", base, buildJsonObject {})

    private suspend fun emulatorFixture(block: suspend (FirestoreSyncTransport, AccountSession) -> Unit) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("stage5Emulators") == "true")
        LibraryRepositoryProvider.deactivateRoom()
        val runtime = EmulatorSyncRuntime.configure(app, EmulatorEndpoints("127.0.0.1"), false)
        runtime.signOut()
        val session = runtime.start()
        try {
            block(runtime.productionTransport(session), session)
        } finally {
            LibraryRepositoryProvider.deactivateRoom()
        }
    }

    private fun receipt(push: PushOutcome): JsonObject {
        assertTrue("expected a receipt, got $push", push is PushOutcome.Receipt)
        return (push as PushOutcome.Receipt).receipt
    }

    private fun resultRevision(receipt: JsonObject): Long =
        receipt.getValue("result").jsonObject.getValue("revision").jsonPrimitive.long

    @Test fun aCategoryDeleteWithALiveReferenceRetriesWithoutWritingAReceipt() = runBlocking {
        emulatorFixture { transport, _ ->
            val suffix = UUID.randomUUID().toString().replace("-", "").take(20)
            val categoryId = "cat$suffix"
            val reelId = "reel$suffix"

            receipt(transport.push(envelope("createcat$suffix", "categories", categoryId, "CREATE", 0,
                buildJsonObject { put("name", "Alpha") })))
            receipt(transport.push(envelope("createreel$suffix", "reels", reelId, "CREATE", 0, reelPayload(reelId))))
            receipt(transport.push(envelope("createmem$suffix", "memberships", reelId, "CREATE", 0,
                membershipPayload(reelId, categoryId))))

            // C5: the detach has not been delivered yet. That is an ordering wait, not a refusal.
            val deletion = deleteEnvelope("deletecat$suffix", "categories", categoryId, 1)
            assertEquals(PushOutcome.Refused("REFERENCES_PENDING"), transport.push(deletion))

            // No receipt may exist for the waited operation: a receipt is what retires it forever.
            // (Proven below — a stored CONFLICT receipt would be replayed instead of ACCEPTED.)
            // Deliver the detach, then retry the exact same immutable request.
            receipt(transport.push(deleteEnvelope("deletemem$suffix", "memberships", reelId, 1)))
            val accepted = receipt(transport.push(deletion))
            assertEquals("ACCEPTED", accepted.getValue("status").jsonPrimitive.content)
            assertEquals("the waiting request must not be rewritten",
                Json.parseToJsonElement(deletion), accepted.getValue("request"))
            assertEquals(2L, resultRevision(accepted))
            assertTrue(accepted.getValue("result").jsonObject.getValue("deleted").jsonPrimitive.booleanOrNull == true)
        }
    }

    @Test fun aRepeatedCategoryDeleteReplaysItsOwnReceipt() = runBlocking {
        emulatorFixture { transport, _ ->
            val suffix = UUID.randomUUID().toString().replace("-", "").take(20)
            val categoryId = "cat2$suffix"
            receipt(transport.push(envelope("createcat2$suffix", "categories", categoryId, "CREATE", 0,
                buildJsonObject { put("name", "Beta") })))
            val deletion = deleteEnvelope("deletecat2$suffix", "categories", categoryId, 1)
            val first = receipt(transport.push(deletion))
            val second = receipt(transport.push(deletion))
            // Same operation id and same request: the durable receipt is replayed, not rewritten.
            assertEquals(first, second)
            assertEquals(2L, resultRevision(second))
        }
    }
}