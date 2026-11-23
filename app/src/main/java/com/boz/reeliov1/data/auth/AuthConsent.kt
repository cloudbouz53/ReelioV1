package com.boz.reeliov1.data.auth

/**
 * When the app must ask before attaching local data to an account.
 *
 * This is the user-facing half of [com.boz.reeliov1.data.sync.CloudActivation]: that class decides
 * whether a cloud session may *start*, this one decides whether the user has been told what starting
 * it means for the records already on the device. They are separate because a device with no records
 * has nothing to consent to, and a device with records deserves a sentence even when it is the same
 * account signing back in.
 *
 * Consent is stored per uid, so an account added later cannot inherit an earlier account's answer.
 */
object AuthConsent {

    enum class Reason {
        /** Local records exist and no account owns them yet. */
        LOCAL_DATA_WITHOUT_ACCOUNT,

        /** Local records belong to one account and another is being attached or opened. */
        ACCOUNT_SWITCH_WITH_LOCAL_DATA
    }

    sealed interface Decision {
        data object Proceed : Decision
        data class ConsentRequired(val reason: Reason) : Decision
    }

    /** Durable per-uid flag. Kept tiny so it can be a SharedPreferences entry, not a table. */
    interface Store {
        fun get(uid: String): Boolean
        fun put(uid: String, granted: Boolean)
    }

    fun decide(localRecords: Int, signedInUid: String?, targetUid: String?): Decision = when {
        localRecords <= 0 -> Decision.Proceed
        signedInUid == null -> Decision.ConsentRequired(Reason.LOCAL_DATA_WITHOUT_ACCOUNT)
        targetUid != null && targetUid != signedInUid ->
            Decision.ConsentRequired(Reason.ACCOUNT_SWITCH_WITH_LOCAL_DATA)
        else -> Decision.Proceed
    }

    fun hasConsent(store: Store, uid: String): Boolean = store.get(uid)

    fun record(store: Store, uid: String) = store.put(uid, true)

    /** Test double and the shape SharedPreferences implements. */
    class MemoryStore : Store {
        private val values = mutableMapOf<String, Boolean>()
        override fun get(uid: String): Boolean = values[uid] == true
        override fun put(uid: String, granted: Boolean) {
            values[uid] = granted
        }
    }
}
