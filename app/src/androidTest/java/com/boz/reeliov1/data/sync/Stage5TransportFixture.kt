package com.boz.reeliov1.data.sync

import android.app.Application
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.local.LibraryRepositoryProvider
import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import java.util.UUID

/**
 * Shared production-transport fixture for the cloud settlement legs (gate plan Task 7).
 *
 * Deliberately a copy of `LibraryDataIntegritySyncInstrumentationTest`'s private fixture rather than
 * a refactor of it: that class's 2/2 evidence stays bound to its own unmodified source.
 */
internal object Stage5TransportFixture {
    val app: Application
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    fun suffix(): String = UUID.randomUUID().toString().replace("-", "").take(20)

    fun reelPayload(id: String, title: String = "Integrity $id") = buildJsonObject {
        put("title", title)
        put("originalUrl", "https://example.invalid/$id")
        put("platform", "other")
    }

    fun membershipPayload(reelId: String, categoryId: String?) = buildJsonObject {
        put("reelId", reelId)
        put("categoryId", categoryId?.let(::JsonPrimitive) ?: JsonNull)
    }

    fun envelope(operationId: String, type: String, id: String, kind: String, base: Long, payload: JsonObject) =
        buildJsonObject {
            put("operationId", operationId)
            put("schemaVersion", 1)
            put("entityType", type)
            put("entityId", id)
            put("kind", kind)
            put("baseRevision", base)
            put("payload", payload)
        }.toString()

    fun deleteEnvelope(operationId: String, type: String, id: String, base: Long) =
        envelope(operationId, type, id, "DELETE", base, buildJsonObject {})

    suspend fun emulatorFixture(block: suspend (FirestoreSyncTransport, AccountSession) -> Unit) {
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

    fun receipt(push: PushOutcome): JsonObject {
        assertTrue("expected a receipt, got $push", push is PushOutcome.Receipt)
        return (push as PushOutcome.Receipt).receipt
    }

    fun resultRevision(receipt: JsonObject): Long =
        receipt.getValue("result").jsonObject.getValue("revision").jsonPrimitive.long

    fun status(receipt: JsonObject): String = receipt.getValue("status").jsonPrimitive.content

    suspend fun doc(uid: String, kind: String, id: String): DocumentSnapshot =
        FirebaseFirestore.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
            .collection("users/$uid/$kind").document(id).get().awaitResult()

    suspend fun receiptExists(uid: String, operationId: String): Boolean =
        FirebaseFirestore.getInstance(FirebaseApp.getInstance("reelio-stage5-emulator"))
            .collection("users/$uid/receipts").document(operationId).get().awaitResult().exists()
}