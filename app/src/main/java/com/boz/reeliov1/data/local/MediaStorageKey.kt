package com.boz.reeliov1.data.local

import java.security.MessageDigest

/** An installer identity, not a filesystem resolver or authorization credential. */
internal class MediaStorageKey private constructor(val value: String) {
    companion object {
        private val allocation = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        internal fun ownerHash(owner: String): String {
            require(owner.isNotBlank())
            return MessageDigest.getInstance("SHA-256").digest(owner.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
        fun fromAllocation(owner: String, id: String): MediaStorageKey {
            require(allocation.matches(id))
            return MediaStorageKey("${ownerHash(owner)}/$id")
        }
        fun parse(owner: String, value: String): MediaStorageKey {
            val prefix = ownerHash(owner) + "/"
            require(value.startsWith(prefix) && allocation.matches(value.substring(prefix.length)))
            return MediaStorageKey(value)
        }
    }
}
