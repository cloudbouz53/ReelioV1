package com.boz.reeliov1.data.sync

import com.boz.reeliov1.data.local.FirebaseBase
import com.boz.reeliov1.data.local.NoteEntity
import com.boz.reeliov1.data.local.RecoveryComponentEntity
import com.boz.reeliov1.data.local.RecoveryConflictEntity
import com.boz.reeliov1.data.local.ReelEntity

/** Immutable values read under one owner/session transaction. */
data class KnowledgeSnapshot(
    val reel: ReelEntity,
    val notes: List<NoteEntity>,
    val reelGeneration: RecoveryComponentEntity?,
    val noteGenerations: List<RecoveryComponentEntity>,
    val base: FirebaseBase?,
    val complete: Boolean = true,
    val localBlocks: List<RecoveryConflictEntity> = emptyList(),
    /**
     * The knowledge tier's own last-applied remote revision (T01 `knowledge_remote_state`), never
     * `reel.remoteVersion`. The two are independent server counters; a metadata acknowledgement at
     * revision 100 must not suppress a knowledge document at revision 2 (R09).
     */
    val observedKnowledgeRevision: Long = 0L
)
