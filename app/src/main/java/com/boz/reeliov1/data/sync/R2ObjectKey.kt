package com.boz.reeliov1.data.sync

import java.security.MessageDigest

/**
 * A Cloudflare R2 object identity, as stored in Room and Firestore.
 *
 * This is a *reference*, never a credential: it carries no bucket secret, no signed query string and
 * no expiry. Authorised access is granted by the Cloudflare Worker, which re-derives the owner scope
 * from this key and compares it against the verified Firebase ID token's `uid`. The key is therefore
 * the one place where cross-user access can be prevented before any network call, and the one place
 * where the Worker can prove ownership without trusting a client-supplied field.
 *
 * Layout: `u/<ownerScope>/<kind>/<id>[.<ext>]`
 *
 *  - [ownerScope] is a truncated SHA-256 of the Firebase uid. It is deterministic so the Worker can
 *    recompute it from the token, but not reversible, so a leaked key never discloses a uid and keys
 *    are not enumerable by guessing a user id.
 *  - [kind] is a closed set, so a key can never point at an object class the app does not own.
 *  - [id] is the stable client id of the owning record, which is what makes uploads idempotent and
 *    what lets a tombstone find its object to delete.
 */
class R2ObjectKey private constructor(val value: String) {

    val kind: Kind get() = requireNotNull(Kind.of(value.split('/')[2])) { "INVALID_KEY" }
    val ownerScope: String get() = value.split('/')[1]
    /** Object name inside the kind prefix, without the extension. */
    val objectId: String get() = value.substringAfterLast('/').substringBeforeLast('.')

    fun sameOwnerAs(uid: String): Boolean = ownerScope == ownerScopeOf(uid)

    /** The stored identity without its extension; used to detect duplicates across re-uploads. */
    fun withoutExtension(): String = value.substringBeforeLast('.')

    override fun equals(other: Any?): Boolean = other is R2ObjectKey && other.value == value
    override fun hashCode(): Int = value.hashCode()
    override fun toString(): String = value

    enum class Kind(val wire: String, val mimes: Set<String>) {
        VIDEO("video", setOf("video/mp4", "video/quicktime", "video/webm")),
        AUDIO("audio", setOf("audio/mpeg", "audio/mp4", "audio/aac", "audio/wav", "audio/webm")),
        IMAGE("image", setOf("image/jpeg", "image/png", "image/webp", "image/gif")),
        PDF("pdf", setOf("application/pdf")),
        TRANSCRIPT("transcript", setOf("text/plain", "application/json")),
        CONTENT("content", setOf("text/plain", "application/json"));

        companion object {
            fun of(wire: String): Kind? = entries.firstOrNull { it.wire == wire }
            fun forMime(mime: String): Kind? = entries.firstOrNull { mime in it.mimes }
        }
    }

    companion object {
        /** Total encoded length ceiling; keeps a key inside every Firestore/UUID field budget. */
        const val MAX_LENGTH = 256

        private val ID = Regex("[A-Za-z0-9_-]{1,64}")
        private val SCOPE = Regex("[0-9a-f]{32}")
        private val EXTENSION = Regex("[a-z0-9]{1,5}")
        private val MIME = Regex("[a-z0-9]+/[a-z0-9.+\\-]{1,64}")

        /**
         * Non-reversible owner scope. 128 bits of SHA-256 is far beyond collision relevance for this
         * purpose and keeps the key short enough to embed in a Firestore document.
         */
        fun ownerScopeOf(uid: String): String {
            require(uid.isNotBlank() && uid.length <= 128) { "INVALID_OWNER" }
            return MessageDigest.getInstance("SHA-256")
                .digest(uid.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
                .substring(0, 32)
        }

        /**
         * Allocates the key for one owned object. [extension] is derived from the MIME type rather
         * than trusted from a filename, so a key can never carry a path traversal or a second
         * extension.
         */
        fun allocate(uid: String, kind: Kind, id: String, mime: String): R2ObjectKey {
            require(ID.matches(id)) { "INVALID_OBJECT_ID" }
            require(isAllowedMime(kind, mime)) { "UNSUPPORTED_MIME" }
            val extension = extensionFor(mime)
            val key = "u/${ownerScopeOf(uid)}/${kind.wire}/$id${if (extension == null) "" else ".$extension"}"
            require(key.length <= MAX_LENGTH) { "KEY_TOO_LONG" }
            return R2ObjectKey(key)
        }

        /**
         * Parses a key that arrived from the wire. Rejects anything that is not a canonical key, so a
         * hostile or corrupted payload cannot smuggle a signed URL, a traversal, or a foreign bucket.
         */
        fun parse(value: String): R2ObjectKey {
            require(value.length in 7..MAX_LENGTH) { "INVALID_KEY" }
            require(!value.startsWith("/") && !value.contains("//")) { "INVALID_KEY" }
            val parts = value.split('/')
            require(parts.size == 4 && parts[0] == "u") { "INVALID_KEY" }
            require(SCOPE.matches(parts[1])) { "INVALID_KEY" }
            val kind = requireNotNull(Kind.of(parts[2])) { "INVALID_KEY" }
            val name = parts[3]
            val dot = name.lastIndexOf('.')
            val id = if (dot < 0) name else name.substring(0, dot)
            require(ID.matches(id)) { "INVALID_KEY" }
            if (dot >= 0) {
                val extension = name.substring(dot + 1)
                require(EXTENSION.matches(extension)) { "INVALID_KEY" }
                require(kind.mimes.any { extensionFor(it) == extension }) { "INVALID_KEY" }
            }
            return R2ObjectKey(value)
        }

        /** Parses and simultaneously proves the key belongs to [uid]. */
        fun parseOwned(uid: String, value: String): R2ObjectKey =
            parse(value).also { require(it.sameOwnerAs(uid)) { "CROSS_OWNER_KEY" } }

        fun isAllowedMime(kind: Kind, mime: String): Boolean = MIME.matches(mime) && mime in kind.mimes

        private fun extensionFor(mime: String): String? = when (mime) {
            "video/mp4" -> "mp4"
            "video/quicktime" -> "mov"
            "video/webm" -> "webm"
            "audio/mpeg" -> "mp3"
            "audio/mp4" -> "m4a"
            "audio/aac" -> "aac"
            "audio/wav" -> "wav"
            "audio/webm" -> "weba"
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "application/pdf" -> "pdf"
            "text/plain" -> "txt"
            "application/json" -> "json"
            else -> null
        }
    }
}
