package com.boz.reeliov1.data.management

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SnapshotFileCaptureTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun capture(source: File, limit: Long = 100, authorize: () -> Unit = {}): SnapshotFileCapture.Evidence? =
        SnapshotFileCapture.copy(temporary.root, source, File(temporary.root, "copy"), limit, authorize)

    @Test fun copiesAndHashesExactContent() {
        val source = temporary.newFile("source").apply { writeText("abc") }
        val evidence = requireNotNull(capture(source))
        assertEquals(3L, evidence.bytes)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", evidence.sha256)
        assertEquals("abc", File(temporary.root, "copy").readText())
    }
    @Test fun missingIsExplicitWithoutArtifact() {
        assertNull(capture(File(temporary.root, "absent")))
        assertFalse(File(temporary.root, "copy").exists())
    }
    @Test fun oversizedDoesNotCreateArtifact() {
        val source = temporary.newFile("source").apply { writeText("abcd") }
        assertThrows(IllegalStateException::class.java) { capture(source, 3) }
        assertFalse(File(temporary.root, "copy").exists())
    }
    @Test fun cancellationRemovesOnlyNewDestination() {
        val source = temporary.newFile("source").apply { writeText("abc") }
        var calls = 0
        assertThrows(IllegalStateException::class.java) { capture(source) { check(++calls < 3) } }
        assertEquals("abc", source.readText())
        assertFalse(File(temporary.root, "copy").exists())
    }
    @Test fun rejectsForeignRoot() {
        val other = temporary.newFolder("other")
        val source = temporary.newFile("source")
        assertThrows(IllegalStateException::class.java) {
            SnapshotFileCapture.copy(other, source, File(other, "copy"), 100) {}
        }
    }
    @Test fun detectsSameSizeMutationWithRestoredTimestamp() {
        val source = temporary.newFile("source").apply { writeText("abc") }
        val timestamp = source.lastModified()
        var calls = 0
        assertThrows(IllegalStateException::class.java) {
            capture(source) {
                if (++calls == 4) { source.writeText("xyz"); check(source.setLastModified(timestamp)) }
            }
        }
        assertFalse(File(temporary.root, "copy").exists())
    }
    @Test fun rejectsSymlink() {
        val source = temporary.newFile("source")
        val link = File(temporary.root, "link")
        Files.createSymbolicLink(link.toPath(), source.toPath())
        assertThrows(IllegalStateException::class.java) { capture(link) }
    }
    @Test fun finalSourceVerificationDetectsEditsAfterCopy() {
        val source = temporary.newFile("source").apply { writeText("abc") }
        val evidence = requireNotNull(capture(source))
        SnapshotFileCapture.verify(temporary.root, source, evidence) {}
        source.writeText("xyz")
        assertThrows(IllegalStateException::class.java) { SnapshotFileCapture.verify(temporary.root, source, evidence) {} }
    }
    @Test fun finalSourceVerificationRejectsDisappearance() {
        val source = temporary.newFile("source").apply { writeText("abc") }
        val evidence = requireNotNull(capture(source))
        assertTrue(source.delete())
        assertThrows(IllegalStateException::class.java) { SnapshotFileCapture.verify(temporary.root, source, evidence) {} }
    }
    @Test fun finalSourceVerificationStillChecksCancellation() {
        val source = temporary.newFile("source").apply { writeText("abc") }
        val evidence = requireNotNull(capture(source))
        assertThrows(IllegalStateException::class.java) { SnapshotFileCapture.verify(temporary.root, source, evidence) { error("cancelled") } }
        assertEquals("abc", File(temporary.root, "copy").readText())
    }
    @Test fun neverOverwritesExistingDestination() {
        val source = temporary.newFile("source")
        temporary.newFile("copy").writeText("retained")
        assertThrows(IllegalStateException::class.java) { capture(source) }
        assertEquals("retained", File(temporary.root, "copy").readText())
    }
}
