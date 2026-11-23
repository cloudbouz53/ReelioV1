package com.boz.reeliov1.data.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The single answer to "does this entity effectively exist, and what does it hold?" (DI-01).
 *
 * The library has two representations of the same owner-scoped identity: canonical Room rows (written
 * by the local mutation writer and the knowledge tier) and the metadata protocol projection
 * (`firebase_base` + `firebase_draft`). Reads, detail guards, mutation validation and derived counts
 * used to answer that question differently — the router listed a canonical-only category but its
 * delete path demanded a projected record, and a deleted canonical row could be re-merged over a
 * metadata tombstone (or the reverse), producing a ghost that could not be deleted.
 *
 * Rules, in precedence order:
 *  1. An explicit deletion on **either** representation wins. A tombstone is terminal; re-merging a
 *     live row from the other representation never revives it.
 *  2. A projected record, when present, is the authoritative payload — including an explicit `null`
 *     membership category (the user detached it). A projected membership tombstone therefore never
 *     falls back to a stale canonical assignment.
 *  3. With no projected record, a live canonical row is a valid identity (canonical-only rows).
 *  4. Foreign-owner rows are never this owner's identity.
 *
 * Pure by construction: no I/O, no clocks, no persistence. Callers pass one owner-scoped snapshot of
 * raw bases/drafts plus the canonical row and tombstone marker they looked up inside their own
 * transaction.
 */
object FirebaseLibraryState {
    enum class State { LIVE, DELETED, MISSING }

    data class ReelIdentity(val id: String, val state: State, val canonical: Boolean) {
        val live: Boolean get() = state == State.LIVE
    }

    data class CategoryIdentity(val id: String, val state: State, val name: String = "") {
        val live: Boolean get() = state == State.LIVE
    }

    data class MembershipIdentity(
        val reelId: String,
        val state: State,
        val categoryId: String?,
        val projected: Boolean
    ) {
        val live: Boolean get() = state == State.LIVE
    }

    fun category(
        id: String,
        owner: String,
        bases: List<FirebaseBase>,
        drafts: List<FirebaseDraft>,
        canonical: CategoryEntity?,
        tombstoned: Boolean
    ): CategoryIdentity {
        val base = bases.firstOrNull { it.uid == owner && it.kind == "categories" && it.id == id }
        val draft = drafts.firstOrNull { it.uid == owner && it.kind == "categories" && it.id == id }
        val owned = canonical?.takeIf { it.userId == owner }
        val canonicalDeleted = owned?.deletedAtMs != null || tombstoned
        val confirmedMetadataDeleted = base?.deleted == true
        val draftDeleted = draft?.deleted == true
        if (confirmedMetadataDeleted || canonicalDeleted || draftDeleted) {
            return CategoryIdentity(id, State.DELETED)
        }
        val projected = projectedRow("categories", id, owner, bases, drafts)
        val projName = projected?.let(::nameOf)
        val hasLocalRenameIntent = owned != null && owned.syncState == SyncStates.PENDING && draft == null
        return when {
            hasLocalRenameIntent -> CategoryIdentity(id, State.LIVE, owned.name)
            projName != null && projName.isNotEmpty() -> CategoryIdentity(id, State.LIVE, projName)
            owned != null -> CategoryIdentity(id, State.LIVE, owned.name)
            projected != null -> CategoryIdentity(id, State.LIVE, projName ?: "")
            else -> CategoryIdentity(id, State.MISSING)
        }
    }

    fun reel(
        id: String,
        owner: String,
        bases: List<FirebaseBase>,
        drafts: List<FirebaseDraft>,
        canonical: ReelEntity?,
        tombstoned: Boolean,
        sourceArchived: Boolean
    ): ReelIdentity {
        val base = bases.firstOrNull { it.uid == owner && it.kind == "reels" && it.id == id }
        val draft = drafts.firstOrNull { it.uid == owner && it.kind == "reels" && it.id == id }
        val owned = canonical?.takeIf { it.userId == owner }
        val canonicalDeleted = owned?.deletedAtMs != null || tombstoned
        val confirmedMetadataDeleted = base?.deleted == true
        val draftDeleted = draft?.deleted == true
        // A committed Save-as-New archives its source: that row is read-only history, not library content.
        return when {
            sourceArchived || confirmedMetadataDeleted || canonicalDeleted || draftDeleted ->
                ReelIdentity(id, State.DELETED, owned != null)
            owned != null -> ReelIdentity(id, State.LIVE, canonical = true)
            draft != null || base != null -> ReelIdentity(id, State.LIVE, canonical = false)
            else -> ReelIdentity(id, State.MISSING, canonical = false)
        }
    }

    /**
     * Effective membership of one reel. Presence of a projected record is authoritative over the
     * canonical row, including an explicit `null` category: a detach must not be resurrected by a
     * stale canonical assignment, and a projected tombstone must not fall back to it either.
     */
    fun membership(
        reelId: String,
        owner: String,
        bases: List<FirebaseBase>,
        drafts: List<FirebaseDraft>,
        canonical: MembershipEntity?
    ): MembershipIdentity {
        val base = bases.firstOrNull { it.uid == owner && it.kind == "memberships" && it.id == reelId }
        val draft = drafts.firstOrNull { it.uid == owner && it.kind == "memberships" && it.id == reelId }
        val owned = canonical?.takeIf { it.userId == owner }
        val canonicalDeleted = owned?.deletedAtMs != null
        val confirmedMetadataDeleted = base?.deleted == true
        val draftDeleted = draft?.deleted == true

        if (confirmedMetadataDeleted || canonicalDeleted || draftDeleted) {
            return MembershipIdentity(reelId, State.DELETED, null, projected = (draft != null || base != null))
        }

        val projected = projectedRow("memberships", reelId, owner, bases, drafts)
        if (projected != null) {
            return MembershipIdentity(reelId, State.LIVE, categoryIdOf(projected), projected = true)
        }
        if (owned == null) {
            return MembershipIdentity(reelId, State.MISSING, null, projected = false)
        }
        return MembershipIdentity(reelId, State.LIVE, owned.categoryId, projected = false)
    }

    /** An assignment to a category that is no longer effectively live reads as Uncategorized. */
    fun liveCategory(categoryId: String?, liveIds: Set<String>): String? = categoryId?.takeIf { it in liveIds }

    private sealed interface Projected {
        val deleted: Boolean
        val payload: String
    }

    private class BaseRow(private val row: FirebaseBase) : Projected {
        override val deleted get() = row.deleted
        override val payload get() = row.payload
    }

    private class DraftRow(private val row: FirebaseDraft) : Projected {
        override val deleted get() = row.deleted
        override val payload get() = row.payload
    }

    /**
     * The draft is the user's latest explicit intent, so it wins over an acknowledged base for the
     * same owner-scoped identity. A row written by another owner is not this owner's record.
     */
    private fun projectedRow(
        kind: String,
        id: String,
        owner: String,
        bases: List<FirebaseBase>,
        drafts: List<FirebaseDraft>
    ): Projected? {
        drafts.firstOrNull { it.uid == owner && it.kind == kind && it.id == id }?.let { return DraftRow(it) }
        return bases.firstOrNull { it.uid == owner && it.kind == kind && it.id == id }?.let(::BaseRow)
    }

    private fun nameOf(row: Projected): String =
        runCatching { Json.parseToJsonElement(row.payload).jsonObject.getValue("name").jsonPrimitive.content }
            .getOrDefault("")

    private fun categoryIdOf(row: Projected): String? {
        val payload = runCatching { Json.parseToJsonElement(row.payload).jsonObject }.getOrNull() ?: return null
        val element = payload["categoryId"] ?: return null
        if (element is JsonNull) return null
        return runCatching { element.jsonPrimitive.content }.getOrNull()
    }
}