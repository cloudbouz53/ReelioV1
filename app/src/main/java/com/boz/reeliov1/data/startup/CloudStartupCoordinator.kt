package com.boz.reeliov1.data.startup

import com.boz.reeliov1.data.local.importer.MigrationStatus
import com.boz.reeliov1.data.sync.CloudActivation
import com.boz.reeliov1.data.sync.CloudActivationGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Everything the production start-up sequence needs, as ports. Each one is a separate object because
 * each has a different failure mode: identity can be absent, admission is durable, migration can be
 * blocked, sync can be unavailable. A single "start everything" helper could not tell them apart.
 */
internal interface StartupIdentity {
    /** The currently authenticated uid, or null. Never creates a principal. */
    fun currentUid(): String?
}

internal interface StartupSessions {
    /** Durably admits the observed uid (active generation committed in Room) before returning. */
    suspend fun admit()

    /** Retires the active generation. Safe to call when nothing is admitted. */
    suspend fun fence()
}

internal interface StartupLocalRecords {
    /** Local records this device holds that a migration would have to carry over. */
    suspend fun count(): Int

    /** Durable checkpoint: this uid already had its local records migrated. */
    suspend fun migrationCompleted(uid: String): Boolean
}

internal interface StartupMigration {
    /** Runs (or resumes) the legacy→Room migration for uid. Never deletes the legacy source. */
    suspend fun run(uid: String): MigrationStatus
}

internal interface StartupSync {
    suspend fun start(uid: String)
    suspend fun stop()
}

/** Durable record of the user's explicit consent to attach existing local data to an account. */
internal interface StartupConsent {
    suspend fun confirmed(uid: String): Boolean
    suspend fun confirm(uid: String)
}

/**
 * Observable result of the start-up sequence. Every value is a state the UI can render and the
 * repository provider can branch on; none of them is "partially started".
 */
sealed interface CloudStartupState {
    /** No usable Firebase configuration, or explicitly disabled: the app is local-only. Nothing ran. */
    data object Inert : CloudStartupState

    /** Configured, no principal, and nothing local to protect: sign-in can be offered. */
    data object SignedOut : CloudStartupState

    /**
     * Records exist and there is no account. The only safe actions are sign-in or staying local:
     * minting an identity here would attach the library to a principal the user cannot recover.
     */
    data class LocalDataNeedsAccount(val records: Int) : CloudStartupState

    /**
     * The user signed in but has not yet confirmed that this device's existing records become that
     * account's. Nothing was written; the confirmation is per-uid and durable.
     */
    data class LocalDataNeedsConfirmation(val uid: String, val records: Int) : CloudStartupState

    /** Session admitted and sync running for [uid]. */
    data class Ready(val uid: String) : CloudStartupState

    /** Fail-closed terminal state; local data is untouched and the repository stays on the safe path. */
    data class Blocked(val code: String) : CloudStartupState
}

/**
 * The production start-up coordinator.
 *
 * Order is the whole point, and it is fixed here rather than left to call sites:
 *
 *  1. configuration — an unusable Firebase binding stops everything before any SDK call;
 *  2. identity — the principal is *observed*, never created;
 *  3. local record count — decides whether an account is required before anything can be adopted;
 *  4. durable migration checkpoint — a completed migration is not re-run;
 *  5. explicit user consent — existing records are only attached to an account after confirmation;
 *  6. migration — blocked/failed migration stops start-up instead of admitting a half-migrated owner;
 *  7. durable admission — the generation is committed in Room before sync starts;
 *  8. sync — only now does anything leave the device.
 *
 * Recovery after process death needs no special case: nothing here is remembered in memory. A new
 * process re-reads configuration, the principal, the record count and the durable checkpoint, and
 * arrives at the same state. Account switching and sign-out fence first, so a mutation buffered for
 * the previous owner can never land under the next one.
 *
 * This class never signs anybody in. AnonymousSession creation lives in [com.boz.reeliov1.data.auth.
 * FirebaseIdentity] and is deliberately not reachable from here.
 */
internal class CloudStartupCoordinator(
    private val configured: Boolean,
    private val identity: StartupIdentity,
    private val sessions: StartupSessions,
    private val local: StartupLocalRecords,
    private val migration: StartupMigration,
    private val sync: StartupSync,
    private val consent: StartupConsent,
    private val gate: (
        configured: Boolean,
        uid: String?,
        records: Int,
        migrationCompleted: Boolean
    ) -> CloudActivation = CloudActivationGate::decide
) {
    private val mutex = Mutex()
    private var admittedUid: String? = null
    private val _state = MutableStateFlow<CloudStartupState>(CloudStartupState.Inert)
    val state: StateFlow<CloudStartupState> = _state.asStateFlow()

    /** Cold start / restart. Idempotent: calling it twice cannot admit twice or migrate twice. */
    suspend fun start(): CloudStartupState = transition { evaluate() }

    /**
     * Authentication observation entry point. Sign-out and account switches fence and stop sync
     * *before* the new principal is evaluated, so no in-flight write survives the boundary.
     */
    suspend fun onPrincipalChanged(): CloudStartupState = transition {
        val observed = identity.currentUid()?.takeIf { it.isNotBlank() }
        if (observed != admittedUid) {
            stopAndFence()
        }
        evaluate()
    }

    /** Sign-out path: fence first, then let the caller sign the SDK out. */
    suspend fun signOutFence(): CloudStartupState = transition {
        stopAndFence()
        if (!configured) CloudStartupState.Inert else CloudStartupState.SignedOut
    }

    /**
     * The user explicitly accepted that this device's existing records become [uid]'s. Persisted
     * before anything is attached, so an interruption cannot lose the consent and cannot apply it
     * to a different account.
     */
    suspend fun confirmLocalDataAdoption(uid: String): CloudStartupState = transition {
        consent.confirm(uid)
        evaluate()
    }

    private suspend fun stopAndFence() {
        // Sync stops before the fence so nothing can be mid-flight when the generation is retired.
        runCatching { sync.stop() }
        runCatching { sessions.fence() }
        admittedUid = null
    }

    private suspend fun evaluate(): CloudStartupState {
        if (!configured) return CloudStartupState.Inert
        val uid = identity.currentUid()?.takeIf { it.isNotBlank() }
        // An unreadable local source is a blocked state, never "zero records to carry".
        val records = try {
            local.count()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            return failClosed("LOCAL_RECORDS_UNREADABLE")
        }
        val migrated = uid?.let { local.migrationCompleted(it) } ?: false
        return when (val activation = gate(configured, uid, records, migrated)) {
            CloudActivation.NotConfigured -> CloudStartupState.Inert
            CloudActivation.SignInRequired -> CloudStartupState.SignedOut
            is CloudActivation.LocalDataWithoutAccount ->
                CloudStartupState.LocalDataNeedsAccount(activation.records)

            is CloudActivation.MigrationRequired -> {
                val confirmed = consent.confirmed(activation.uid)
                if (!confirmed) {
                    CloudStartupState.LocalDataNeedsConfirmation(activation.uid, activation.records)
                } else {
                    migrateThenAdmit(activation.uid)
                }
            }

            is CloudActivation.Ready -> admitAndStart(activation.uid)
        }
    }

    private suspend fun migrateThenAdmit(uid: String): CloudStartupState {
        val status = try {
            migration.run(uid)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            return failClosed("MIGRATION_ERROR")
        }
        return when (status) {
            // Only these prove the local records are either already carried across or that there was
            // nothing to carry. Everything else must not admit an owner over half-migrated data.
            MigrationStatus.IMPORTED,
            MigrationStatus.RESUMED,
            MigrationStatus.ALREADY_COMPLETED,
            MigrationStatus.EMPTY -> admitAndStart(uid)

            MigrationStatus.BLOCKED -> failClosed("MIGRATION_BLOCKED")
            MigrationStatus.SOURCE_UNAVAILABLE -> failClosed("MIGRATION_SOURCE_UNAVAILABLE")
            MigrationStatus.FAILED -> failClosed("MIGRATION_FAILED")
        }
    }

    private suspend fun admitAndStart(uid: String): CloudStartupState {
        if (admittedUid == uid) return CloudStartupState.Ready(uid)
        return try {
            sessions.admit()
            // Admission may have committed while a concurrent identity change was observed.
            if (identity.currentUid()?.takeIf { it.isNotBlank() } != uid) {
                stopAndFence()
                return failClosed("PRINCIPAL_CHANGED_DURING_ADMISSION")
            }
            sync.start(uid)
            admittedUid = uid
            CloudStartupState.Ready(uid)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Throwable) {
            // Never leave a generation active for an owner we failed to start.
            stopAndFence()
            failClosed("ADMISSION_FAILED")
        }
    }

    private suspend fun failClosed(code: String): CloudStartupState {
        stopAndFence()
        return CloudStartupState.Blocked(code)
    }

    private suspend fun transition(block: suspend () -> CloudStartupState): CloudStartupState =
        mutex.withLock {
            val next = block()
            _state.value = next
            next
        }
}
