package com.boz.reeliov1.data.local

internal object MediaLedgerValidation {
    fun requirePending(ownerUid: String, entry: MediaLedgerEntry) {
        require(ownerUid.isNotBlank() && entry.ownerUid == ownerUid && entry.installationState == "PENDING")
        require(entry.mediaId.isNotBlank() && entry.reelId.isNotBlank() && entry.mediaKind.isNotBlank())
        // Legacy opaque identifiers remain metadata only; they are never installer paths.
        if (!entry.relativeStorageKey.matches(Regex("[a-zA-Z0-9_-]{1,128}"))) {
            MediaStorageKey.parse(ownerUid, entry.relativeStorageKey)
        }
        require(entry.sha256.matches(Regex("[0-9a-f]{64}")) && entry.byteLength >= 0)
        require(entry.createdAt >= 0 && entry.updatedAt == entry.createdAt)
    }
}
