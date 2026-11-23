package com.boz.reeliov1.data.sync

import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the write protocol that used to live only in the emulator's trusted service. These tests are
 * the acceptance criteria for the production data path: a regression here is a data-integrity defect.
 */
class MutationProtocolTest {
    private val uid = "owner-1"

    private fun envelope(
        operationId: String = "op-1",
        entityType: String = "reels",
        entityId: String = "reel-1",
        kind: String = "CREATE",
        baseRevision: Long = 0,
        payload: JsonObject = reelPayload()
    ): String = buildJsonObject {
        put("operationId", operationId)
        put("schemaVersion", 1)
        put("entityType", entityType)
        put("entityId", entityId)
        put("kind", kind)
        put("baseRevision", baseRevision)
        put("payload", payload)
    }.toString()

    private fun reelPayload(
        title: String = "A reel",
        url: String = "https://www.instagram.com/reel/abc",
        platform: String = "instagram"
    ) = buildJsonObject {
        put("title", title); put("originalUrl", url); put("platform", platform)
    }

    private fun entity(
        id: String = "reel-1",
        revision: Long = 1,
        deleted: Boolean = false,
        payload: JsonObject = reelPayload(),
        writeProtocol: Long? = null
    ) = MutationProtocol.Entity(
        id = id, uid = uid, revision = revision, deleted = deleted, payload = payload,
        writeProtocol = writeProtocol
    )

    /** A canonical whole-record document as the reviewed transport writes it. */
    private fun knowledgeEntity(id: String = "reel-1", revision: Long = 1, deleted: Boolean = false) =
        MutationProtocol.Entity(
            id = id, uid = uid, revision = revision, deleted = deleted,
            payload = if (deleted) buildJsonObject { } else knowledgePayload(),
            writeProtocol = MutationProtocol.WRITE_PROTOCOL
        )

    private fun parsed(envelope: String) = MutationProtocol.parse(envelope).getOrThrow()

    // --- envelope validation -------------------------------------------------------------------

    @Test fun parsesAWellFormedEnvelope() {
        val mutation = parsed(envelope())
        assertEquals("op-1", mutation.operationId)
        assertEquals("reels", mutation.entityType)
        assertEquals(0L, mutation.baseRevision)
        assertEquals(reelPayload(), mutation.payload)
    }

    @Test fun rejectsUnknownAndMissingKeys() {
        val extra = Json.parseToJsonElement(envelope()).jsonObject.toMutableMap()
        extra["uid"] = JsonPrimitive("attacker")
        assertTrue(MutationProtocol.parse(JsonObject(extra).toString()).isFailure)

        val missing = Json.parseToJsonElement(envelope()).jsonObject.toMutableMap()
        missing.remove("kind")
        assertTrue(MutationProtocol.parse(JsonObject(missing).toString()).isFailure)
    }

    @Test fun rejectsNonStringIdentifiersAndWrongSchema() {
        assertTrue(MutationProtocol.parse(envelope(operationId = "")).isFailure)
        assertTrue(MutationProtocol.parse(envelope(operationId = "bad id!")).isFailure)
        assertTrue(MutationProtocol.parse(envelope(entityId = "a".repeat(129))).isFailure)
        val wrongSchema = Json.parseToJsonElement(envelope()).jsonObject.toMutableMap()
        wrongSchema["schemaVersion"] = JsonPrimitive(2)
        assertTrue(MutationProtocol.parse(JsonObject(wrongSchema).toString()).isFailure)
    }

    @Test fun createRequiresZeroBaseAndUpdateRequiresPositive() {
        assertTrue(MutationProtocol.parse(envelope(kind = "CREATE", baseRevision = 3)).isFailure)
        assertTrue(MutationProtocol.parse(envelope(kind = "UPDATE", baseRevision = 0)).isFailure)
        assertTrue(MutationProtocol.parse(envelope(kind = "DELETE", baseRevision = 0)).isFailure)
        assertTrue(MutationProtocol.parse(envelope(kind = "UPDATE", baseRevision = 1)).isSuccess)
    }

    @Test fun deleteCarriesNoPayload() {
        assertTrue(MutationProtocol.parse(envelope(kind = "DELETE", baseRevision = 1)).isFailure)
        assertTrue(
            MutationProtocol.parse(
                envelope(kind = "DELETE", baseRevision = 1, payload = buildJsonObject { })
            ).isSuccess
        )
    }

    @Test fun enforcesTheMetadataWirePolicy() {
        // Unknown platform, credential-bearing query, and non-https are all refused.
        assertTrue(MutationProtocol.parse(envelope(payload = reelPayload(platform = "myspace"))).isFailure)
        assertTrue(MutationProtocol.parse(envelope(payload = reelPayload(url = "https://x/y?token=1"))).isFailure)
        assertTrue(MutationProtocol.parse(envelope(payload = reelPayload(url = "http://x/y"))).isFailure)
        assertTrue(
            MutationProtocol.parse(
                envelope(entityType = "categories", payload = buildJsonObject { put("name", "Travel") })
            ).isSuccess
        )
        assertTrue(
            MutationProtocol.parse(
                envelope(entityType = "categories", payload = buildJsonObject { put("name", "") })
            ).isFailure
        )
    }

    @Test fun membershipIsKeyedByItsReel() {
        // The app model is one category per reel; the document id is the reel id.
        val membership = buildJsonObject { put("reelId", "reel-1"); put("categoryId", "cat-1") }
        assertTrue(
            MutationProtocol.parse(
                envelope(entityType = "memberships", entityId = "reel-1", payload = membership)
            ).isSuccess
        )
    }

    @Test fun aPrivateEnvelopeFromAnOlderProtocolIsRefusedAtDispatchNotAtWrite() {
        // Regression: the store must be able to persist an envelope written by a pre-D5 protocol so a
        // dispatcher can record it as terminal REJECTED and keep it as immutable evidence. Policy is
        // therefore enforced here, at the dispatch boundary, and never at persistence time. If this
        // ever becomes isSuccess, a note body would be eligible to leave the device.
        val forbidden = buildJsonObject { put("reelId", "reel-1"); put("text", "PRIVATE BODY") }
        assertTrue(
            MutationProtocol.parse(
                envelope(entityType = "notes", entityId = "note-1", payload = forbidden)
            ).isFailure
        )
    }

    // --- compare-and-set decisions -------------------------------------------------------------

    @Test fun createSucceedsOnlyWhenTheDocumentIsAbsent() {
        val mutation = parsed(envelope(kind = "CREATE"))
        val accepted = MutationProtocol.decide(mutation, null, uid, MutationProtocol.References())
        assertTrue(accepted is MutationProtocol.Decision.Accepted)
        accepted as MutationProtocol.Decision.Accepted
        assertEquals(1L, accepted.entity.revision)
        assertEquals(false, accepted.entity.deleted)
        assertEquals(uid, accepted.entity.uid)

        assertTrue(MutationProtocol.decide(mutation, entity(), uid, MutationProtocol.References()) is MutationProtocol.Decision.Conflict)
        // A tombstoned document is not re-creatable: ids are never reused.
        assertTrue(
            MutationProtocol.decide(mutation, entity(deleted = true), uid, MutationProtocol.References())
                is MutationProtocol.Decision.Conflict
        )
    }

    @Test fun updateRequiresTheExactBaseRevision() {
        val current = entity(revision = 4)
        val stale = MutationProtocol.decide(parsed(envelope(kind = "UPDATE", baseRevision = 3)), current, uid, MutationProtocol.References())
        assertTrue(stale is MutationProtocol.Decision.Conflict)
        assertEquals(current, (stale as MutationProtocol.Decision.Conflict).current)

        val fresh = MutationProtocol.decide(parsed(envelope(kind = "UPDATE", baseRevision = 4)), current, uid, MutationProtocol.References())
        assertEquals(5L, (fresh as MutationProtocol.Decision.Accepted).entity.revision)
    }

    @Test fun updateOnATombstoneIsNeverAccepted() {
        val deleted = MutationProtocol.decide(
            parsed(envelope(kind = "UPDATE", baseRevision = 2)), entity(revision = 2, deleted = true), uid, MutationProtocol.References()
        )
        assertTrue(deleted is MutationProtocol.Decision.Conflict)
    }

    @Test fun deleteWritesATombstoneWithAnEmptyPayload() {
        val decision = MutationProtocol.decide(
            parsed(envelope(kind = "DELETE", baseRevision = 2, payload = buildJsonObject { })),
            entity(revision = 2), uid, MutationProtocol.References()
        ) as MutationProtocol.Decision.Accepted
        assertTrue(decision.entity.deleted)
        assertEquals(buildJsonObject { }, decision.entity.payload)
        assertEquals(3L, decision.entity.revision)
    }

    @Test fun aNoteNeedsALiveReelParent() {
        val note = buildJsonObject { put("reelId", "reel-1") }
        val mutation = parsed(envelope(entityType = "notes", entityId = "note-1", payload = note))
        assertTrue(MutationProtocol.decide(mutation, null, uid, MutationProtocol.References()) is MutationProtocol.Decision.Conflict)
        assertTrue(
            MutationProtocol.decide(mutation, null, uid, MutationProtocol.References(reel = entity(id = "reel-1")))
                is MutationProtocol.Decision.Accepted
        )
        // A tombstoned parent accepts nothing.
        assertTrue(
            MutationProtocol.decide(
                mutation, null, uid, MutationProtocol.References(reel = entity(id = "reel-1", deleted = true))
            ) is MutationProtocol.Decision.Conflict
        )
    }

    @Test fun aMembershipNeedsALiveCategory() {
        val membership = buildJsonObject { put("reelId", "reel-1"); put("categoryId", "cat-1") }
        val mutation = parsed(envelope(entityType = "memberships", entityId = "reel-1", payload = membership))
        val reel = entity(id = "reel-1")
        assertTrue(
            MutationProtocol.decide(mutation, null, uid, MutationProtocol.References(reel = reel))
                is MutationProtocol.Decision.Conflict
        )
        assertTrue(
            MutationProtocol.decide(
                mutation, null, uid,
                MutationProtocol.References(reel = reel, category = entity(id = "cat-1"))
            ) is MutationProtocol.Decision.Accepted
        )
    }

    @Test fun aMembershipMayUseACanonicalKnowledgeParent() {
        // Canonical production reels are whole records under `knowledge/{reelId}` and may never have a
        // `reels` metadata document. The membership must still resolve a live owner record.
        val membership = buildJsonObject { put("reelId", "reel-1"); put("categoryId", "cat-1") }
        val mutation = parsed(envelope(entityType = "memberships", entityId = "reel-1", payload = membership))
        val knowledge = knowledgeEntity(id = "reel-1")
        val category = entity(id = "cat-1", payload = buildJsonObject { put("name", "Travel") })
        assertTrue(
            MutationProtocol.decide(mutation, null, uid, MutationProtocol.References(knowledge = knowledge, category = category))
                is MutationProtocol.Decision.Accepted
        )
        // A tombstoned knowledge record is not a live parent.
        assertTrue(
            MutationProtocol.decide(
                mutation, null, uid,
                MutationProtocol.References(knowledge = knowledge.copy(deleted = true), category = category)
            ) is MutationProtocol.Decision.Conflict
        )
        // A knowledge record for a different reel cannot be borrowed as this membership's parent.
        assertTrue(
            MutationProtocol.decide(
                mutation, null, uid,
                MutationProtocol.References(knowledge = knowledgeEntity(id = "reel-2"), category = category)
            ) is MutationProtocol.Decision.Conflict
        )
    }

    @Test fun aTombstonedMetadataReelIsNotOverriddenByLiveKnowledge() {
        // The metadata projection is authoritative when it exists: deleting the reel must not be
        // undone by a knowledge document that has not been tombstoned yet.
        val membership = buildJsonObject { put("reelId", "reel-1"); put("categoryId", "cat-1") }
        val mutation = parsed(envelope(entityType = "memberships", entityId = "reel-1", payload = membership))
        val deletedMetadata = entity(id = "reel-1", deleted = true)
        val category = entity(id = "cat-1", payload = buildJsonObject { put("name", "Travel") })
        assertTrue(
            MutationProtocol.decide(
                mutation, null, uid,
                MutationProtocol.References(reel = deletedMetadata, knowledge = knowledgeEntity(id = "reel-1"), category = category)
            ) is MutationProtocol.Decision.Conflict
        )
    }

    @Test fun aNoteStillRequiresTheMetadataReelParent() {
        // Notes remain a metadata-tier child; a knowledge record alone must not parent one.
        val note = buildJsonObject { put("reelId", "reel-1") }
        val mutation = parsed(envelope(entityType = "notes", entityId = "note-1", payload = note))
        assertTrue(
            MutationProtocol.decide(
                mutation, null, uid, MutationProtocol.References(knowledge = knowledgeEntity(id = "reel-1"))
            ) is MutationProtocol.Decision.Conflict
        )
    }

    @Test fun aCategoryCannotBeDeletedWhileALiveMembershipReferencesIt() {
        val reel = entity(id = "reel-1", payload = reelPayload())
        val membership = buildJsonObject { put("reelId", "reel-1"); put("categoryId", "cat-1") }
        val categoryEntity = MutationProtocol.Entity(
            id = "cat-1", uid = uid, revision = 1, deleted = false,
            payload = buildJsonObject { put("name", "Travel") }
        )
        val delete = parsed(envelope(entityType = "categories", entityId = "cat-1", kind = "DELETE", baseRevision = 1, payload = buildJsonObject { }))
        assertTrue(
            MutationProtocol.decide(
                delete, categoryEntity, uid,
                MutationProtocol.References(reel = reel, liveMembershipExists = true)
            ) is MutationProtocol.Decision.Conflict
        )
        assertTrue(
            MutationProtocol.decide(delete, categoryEntity, uid, MutationProtocol.References(liveMembershipExists = false))
                is MutationProtocol.Decision.Accepted
        )
        assertNotNull(membership)
    }

    // --- receipts and idempotency --------------------------------------------------------------

    @Test fun receiptEchoesTheRequestAndHasExactlyFourKeys() {
        val mutation = parsed(envelope())
        val decision = MutationProtocol.decide(mutation, null, uid, MutationProtocol.References())
        val receipt = (decision as MutationProtocol.Decision.Accepted).receipt
        assertEquals(setOf("schemaVersion", "request", "status", "result"), receipt.keys)
        assertEquals(Json.parseToJsonElement(envelope()), receipt["request"])
        assertEquals("ACCEPTED", receipt["status"]?.jsonPrimitive?.content)
        assertEquals(1L, receipt.getValue("result").jsonObject.getValue("revision").jsonPrimitive.long)
    }

    @Test fun conflictReceiptCarriesTheCurrentRevisionAndNoWriteEvidence() {
        val receipt = MutationProtocol.decide(
            parsed(envelope(kind = "UPDATE", baseRevision = 1)), entity(revision = 9), uid, MutationProtocol.References()
        ).let { (it as MutationProtocol.Decision.Conflict).receipt }
        assertEquals("CONFLICT", receipt["status"]?.jsonPrimitive?.content)
        assertEquals(9L, receipt.getValue("result").jsonObject.getValue("revision").jsonPrimitive.long)
    }

    @Test fun conflictOnAMissingDocumentCarriesNullResult() {
        val receipt = MutationProtocol.decide(
            parsed(envelope(kind = "UPDATE", baseRevision = 1)), null, uid, MutationProtocol.References()
        ).let { (it as MutationProtocol.Decision.Conflict).receipt }
        assertEquals(JsonNull, receipt["result"])
        // Null result is legal only for a conflict; the store relies on this.
        assertEquals("CONFLICT", receipt["status"]?.jsonPrimitive?.content)
    }

    @Test fun replayingAnOperationIdWithTheSameRequestIsNotADecision() {
        val mutation = parsed(envelope())
        assertNull(MutationProtocol.replay(mutation.raw, mutation))
        assertNull(MutationProtocol.replay(null, mutation))
    }

    @Test fun reusingAnOperationIdWithADifferentRequestIsAViolation() {
        val mutation = parsed(envelope())
        val other = parsed(envelope(entityId = "reel-2"))
        val replay = MutationProtocol.replay(other.raw, mutation)
        assertTrue(replay is MutationProtocol.Decision.OperationIdReused)
        assertEquals(JsonNull, (replay as MutationProtocol.Decision.OperationIdReused).receipt["result"])
    }

    // --- document decoding ---------------------------------------------------------------------

    @Test fun decodesTheExactDocumentShapeOnly() {
        val document = entity(revision = 3).toJson()
        assertEquals(entity(revision = 3), MutationProtocol.decode(uid, document))

        val extra = document.toMutableMap(); extra["updatedAt"] = JsonPrimitive(1)
        assertTrue(runCatching { MutationProtocol.decode(uid, JsonObject(extra)) }.isFailure)

        val missing = document.toMutableMap(); missing.remove("payload")
        assertTrue(runCatching { MutationProtocol.decode(uid, JsonObject(missing)) }.isFailure)

        assertTrue(runCatching { MutationProtocol.decode("someone-else", document) }.isFailure)
        assertTrue(runCatching { MutationProtocol.decode(uid, entity(revision = 0).toJson()) }.isFailure)
    }

    @Test fun receiptDecoderAcceptsOnlyTheFourKeySurface() {
        val receipt = MutationProtocol.decide(
            parsed(envelope()), null, uid, MutationProtocol.References()
        ).let { (it as MutationProtocol.Decision.Accepted).receipt }
        assertEquals(receipt, MutationProtocol.decodeReceipt(receipt))
        val broken = receipt.toMutableMap(); broken["extra"] = JsonPrimitive(true)
        assertTrue(runCatching { MutationProtocol.decodeReceipt(JsonObject(broken)) }.isFailure)
    }

    // --- T2: historical-writer exclusion ---------------------------------------------------------
    // A whole-document write cannot prove it understood every field; the schema-3 payload version is
    // therefore not enough to exclude an unknown historical but still-schema-3 binary. The knowledge
    // entity carries a new top-level write-protocol marker that only the reviewed transport emits.

    private fun knowledgePayload() = buildJsonObject {
        put("schemaVersion", 3)
        put("title", "A knowledge record")
        put("originalUrl", "https://www.instagram.com/reel/abc")
        put("platform", "instagram")
        put("createdAtMs", 1_700_000_000_000L)
    }

    private fun knowledgeMutation(
        kind: String = "CREATE",
        baseRevision: Long = 0,
        payload: JsonObject = knowledgePayload()
    ) = parsed(
        envelope(entityType = "knowledge", entityId = "reel-1", kind = kind, baseRevision = baseRevision, payload = payload)
    )

    @Test fun knowledgeWritesCarryTheWriteProtocolMarker() {
        // The marker value is part of the deployed rules contract; a change here is a protocol bump.
        assertEquals(2L, MutationProtocol.WRITE_PROTOCOL)
        val create = MutationProtocol.decide(knowledgeMutation(), null, uid, MutationProtocol.References())
            as MutationProtocol.Decision.Accepted
        assertEquals(2L, create.entity.writeProtocol)
        val document = create.entity.toJson()
        assertEquals(7, document.keys.size)
        assertEquals(2L, document.getValue("writeProtocol").jsonPrimitive.long)
        // The receipt's result is the write evidence a replay compares, so it carries the marker too.
        assertEquals(
            2L,
            create.receipt.getValue("result").jsonObject.getValue("writeProtocol").jsonPrimitive.long
        )

        // A tombstone is a live write; an unmarked deleter must be excluded exactly like an editor.
        val tomb = MutationProtocol.decide(
            knowledgeMutation(kind = "DELETE", baseRevision = 1, payload = buildJsonObject { }),
            entity(id = "reel-1", payload = knowledgePayload()),
            uid,
            MutationProtocol.References()
        ) as MutationProtocol.Decision.Accepted
        assertTrue(tomb.entity.deleted)
        assertEquals(2L, tomb.entity.writeProtocol)
    }

    @Test fun metadataEntitiesNeverCarryTheWriteProtocolMarker() {
        val create = MutationProtocol.decide(parsed(envelope()), null, uid, MutationProtocol.References())
            as MutationProtocol.Decision.Accepted
        assertNull(create.entity.writeProtocol)
        assertEquals(
            setOf("id", "uid", "schemaVersion", "revision", "deleted", "payload"),
            create.entity.toJson().keys
        )
    }

    @Test fun knowledgeDocumentsReadLegacyOrMarkedShapesAndRefuseAnyOtherMarker() {
        // A document stored before the marker stays readable; the candidate must be able to tombstone it.
        val legacy = entity(id = "reel-1", payload = knowledgePayload()).toJson()
        assertEquals(6, legacy.keys.size)
        assertEquals(
            entity(id = "reel-1", payload = knowledgePayload()),
            MutationProtocol.decode(uid, legacy, entityType = "knowledge")
        )
        val marked = entity(id = "reel-1", payload = knowledgePayload(), writeProtocol = 2).toJson()
        assertEquals(2L, MutationProtocol.decode(uid, marked, entityType = "knowledge").writeProtocol)

        val future = marked.toMutableMap(); future["writeProtocol"] = JsonPrimitive(3)
        assertTrue(runCatching { MutationProtocol.decode(uid, JsonObject(future), entityType = "knowledge") }.isFailure)
        // The marker is knowledge-only: a metadata document may not grow it.
        assertTrue(runCatching { MutationProtocol.decode(uid, marked, entityType = "reels") }.isFailure)
    }

    // --- membership parent ordering ------------------------------------------------------------

    private fun membershipPayload(reelId: String = "reel-1", categoryId: String? = null) = buildJsonObject {
        put("reelId", reelId)
        put("categoryId", categoryId?.let(::JsonPrimitive) ?: JsonNull)
    }

    private fun membership(kind: String = "CREATE", baseRevision: Long = 0, payload: JsonObject = membershipPayload()) =
        parsed(
            envelope(
                entityType = "memberships", entityId = "reel-1",
                kind = kind, baseRevision = baseRevision, payload = payload
            )
        )

    @Test fun aMembershipDeleteIsADecisionAndNeverWaitsForAParent() {
        // The DELETE envelope carries an empty payload by protocol. Treating the missing `reelId` as
        // an absent parent retired nothing and retried forever instead of tombstoning the document.
        val delete = membership(kind = "DELETE", baseRevision = 1, payload = buildJsonObject { })
        assertTrue(!membershipParentPending(delete, MutationProtocol.References()))
        // It must settle through the protocol, which answers CONFLICT when the remote document is
        // absent rather than leaving the operation in a retry loop.
        val decision = MutationProtocol.decide(delete, null, uid, MutationProtocol.References())
        assertTrue(decision is MutationProtocol.Decision.Conflict)
    }

    @Test fun aLiveMembershipCreateWithAnAbsentReelKeepsRetrying() {
        assertTrue(membershipParentPending(membership(), MutationProtocol.References()))
    }

    @Test fun aDeliveredReelTombstoneIsADecisionNotAWait() {
        val tombstoned = entity(id = "reel-1", revision = 1, deleted = true, payload = buildJsonObject { })
        val references = MutationProtocol.References(reel = tombstoned)
        assertTrue(!membershipParentPending(membership(), references))
        // And the protocol records the refusal as a receipt instead of holding the operation.
        val decision = MutationProtocol.decide(membership(), null, uid, references)
        assertTrue(decision is MutationProtocol.Decision.Conflict)
    }

    @Test fun aLiveKnowledgeParentSatisfiesTheReelRequirementWhenMetadataIsAbsent() {
        val knowledge = knowledgeEntity(id = "reel-1")
        assertTrue(!membershipParentPending(membership(), MutationProtocol.References(knowledge = knowledge)))
    }

    @Test fun anAbsentCategoryKeepsTheMoveQueuedUntilItIsAcknowledged() {
        val liveReel = entity(id = "reel-1")
        assertTrue(
            membershipParentPending(
                membership(payload = membershipPayload(categoryId = "category-1")),
                MutationProtocol.References(reel = liveReel)
            )
        )
    }

    @Test fun aDeliveredCategoryReturnsToTheProtocolDecision() {
        val liveReel = entity(id = "reel-1")
        val tombstonedCategory = entity(id = "category-1", revision = 2, deleted = true, payload = buildJsonObject { })
        val references = MutationProtocol.References(reel = liveReel, category = tombstonedCategory)
        assertTrue(
            !membershipParentPending(
                membership(payload = membershipPayload(categoryId = "category-1")),
                references
            )
        )
        val decision = MutationProtocol.decide(
            membership(payload = membershipPayload(categoryId = "category-1")), null, uid, references
        )
        assertTrue(decision is MutationProtocol.Decision.Conflict)
    }

    @Test fun otherChildKindsNeverWaitForAParentInTheTransport() {
        assertTrue(
            !membershipParentPending(
                parsed(envelope(entityType = "reels", payload = reelPayload())),
                MutationProtocol.References()
            )
        )
    }
}
