package com.boz.reeliov1.data.processing

import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class CompletionOwnershipTest {
    @Test fun bindingIsImmutableAcrossReopenAndRetainedAfterCleanup() {
        val root = Files.createTempDirectory("completion-owner").toFile()
        try {
            val original = CompletionOwner("owner-a", "session-a", UUID.randomUUID().toString(), "https://example.com/reel")
            CompletedReelStore(root).bindOwner(original)
            CompletedReelStore(root).bindOwner(original)
            CompletedReelStore(root).remove(original.requestId)
            assertEquals(original, CompletedReelStore(root).readOwner(original.requestId))
            for (other in listOf(original.copy(uid = "owner-b"), original.copy(generation = "new-session"), original.copy(url = "https://example.com/other"))) {
                var rejected = false
                try { CompletedReelStore(root).bindOwner(other) } catch (_: IllegalStateException) { rejected = true }
                assertTrue(rejected)
                assertEquals(original, CompletedReelStore(root).readOwner(original.requestId))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun historicalOrUncertainEvidenceIsNeverClaimed() {
        val root = Files.createTempDirectory("completion-owner").toFile()
        try {
            val owner = CompletionOwner("owner", "session", UUID.randomUUID().toString(), "https://example.com/reel")
            java.io.File(root, owner.requestId).mkdirs()
            var rejected = false
            try { CompletedReelStore(root).bindOwner(owner) } catch (_: IllegalStateException) { rejected = true }
            assertTrue(rejected)
            assertNull(CompletedReelStore(root).readOwner(owner.requestId))
        } finally { root.deleteRecursively() }
    }
}
