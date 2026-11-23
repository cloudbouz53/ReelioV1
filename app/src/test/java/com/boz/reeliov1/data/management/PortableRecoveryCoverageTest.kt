package com.boz.reeliov1.data.management

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the portable projection may claim about the Room v7 recovery tables.
 *
 * `MIGRATION_6_7` adds `recovery_component`, `recovery_manifest` and `recovery_conflict`, and
 * [PortableRoomProjection] serializes none of them. The schema pin moving to 7 is only defensible while
 * that fact is *stated* in the document: `conflicts` in a portable export are old protective conflict
 * headers, and a reader that took them for Issue A recovery records — or took the export for a backup —
 * would be looking at a library with the user's unsaved edit missing.
 */
class PortableRecoveryCoverageTest {

    @Test
    fun `an empty recovery state is the only one that may claim completeness`() {
        val clean = PortableRecoveryCoverage.of(0, 0, 0)
        assertEquals(0, clean.pending)
        assertTrue(clean.claimsCompletenessSafely)
        assertFalse("no export is ever a recovery format", clean.recoverableFromProjection)
        assertEquals("NO_RECOVERY_STATE", clean.toJson().getString("reason"))
    }

    @Test
    fun `recovery rows are counted and marked as not exported`() {
        val coverage = PortableRecoveryCoverage.of(components = 3, manifests = 1, conflicts = 2).toJson()
        assertEquals(6, coverage.getInt("pending"))
        assertFalse("the projection writes none of these tables", coverage.getBoolean("exported"))
        assertFalse(coverage.getBoolean("recoverableFromProjection"))
        assertFalse("this document is an export, not a backup", coverage.getBoolean("completeBackup"))
        assertEquals("RECOVERY_STATE_NOT_PORTABLE", coverage.getString("reason"))
    }

    @Test
    fun `frozen reviews and reserved actions are unexported and block a restore`() {
        // v8 rows hold the user's frozen review bytes and the only durable copy identity. Neither is
        // serialized; a document that counted them as absent would claim a completeness it lacks.
        val coverage = PortableRecoveryCoverage.of(0, 0, 0, reviews = 2, actions = 1).toJson()
        assertEquals(3, coverage.getInt("pending"))
        assertFalse(coverage.getBoolean("completeBackup"))
        assertFalse(coverage.getBoolean("exported"))
        val failure = assertThrows(IllegalStateException::class.java) {
            PortableRecoveryCoverage.verifyRestoreSource(JSONObject().put(PortableRecoveryCoverage.KEY, coverage))
        }
        assertEquals("RECOVERY_STATE_NOT_PORTABLE", failure.message)
    }

    @Test
    fun `a conflict snapshot is never represented as recoverable`() {
        // recovery_conflict.localSnapshot is the user's unsaved edit. Losing it silently is the failure
        // this contract exists to prevent, so it is the one count that blocks a restore.
        val document = JSONObject().put(PortableRecoveryCoverage.KEY, PortableRecoveryCoverage.of(0, 0, 1).toJson())
        val failure = assertThrows(IllegalStateException::class.java) {
            PortableRecoveryCoverage.verifyRestoreSource(document)
        }
        assertEquals("RECOVERY_STATE_NOT_PORTABLE", failure.message)
    }

    @Test
    fun `owed generations and unresolved operations do not block a restore`() {
        // They are sync state the cloud still holds; refusing them would make the debug import path
        // unusable in exactly the staging builds it is for, without protecting a byte of user data.
        PortableRecoveryCoverage.verifyRestoreSource(
            JSONObject().put(PortableRecoveryCoverage.KEY, PortableRecoveryCoverage.of(9, 4, 0).toJson())
        )
    }

    @Test
    fun `a document that claims its recovery rows were exported is self-contradictory`() {
        val contradictory = JSONObject().put(
            PortableRecoveryCoverage.KEY,
            JSONObject().put("conflicts", 0).put("exported", true)
        )
        val failure = assertThrows(IllegalStateException::class.java) {
            PortableRecoveryCoverage.verifyRestoreSource(contradictory)
        }
        assertEquals("PORTABLE_RECOVERY_COVERAGE_CONTRADICTION", failure.message)

        val lyingRecovery = JSONObject().put(
            PortableRecoveryCoverage.KEY,
            JSONObject().put("conflicts", 0).put("recoverableFromProjection", true)
        )
        assertEquals(
            "PORTABLE_RECOVERY_COVERAGE_CONTRADICTION",
            assertThrows(IllegalStateException::class.java) {
                PortableRecoveryCoverage.verifyRestoreSource(lyingRecovery)
            }.message
        )
    }

    @Test
    fun `a coverage block with no numbers is refused, not read as nothing owed`() {
        // Absence of the whole block means "written before this existed". A block that exists but never
        // states its counts means somebody stopped writing the statement, and that must not be read as a
        // clean recovery state.
        val unfinished = JSONObject().put(PortableRecoveryCoverage.KEY, JSONObject().put("manifests", 2))
        assertEquals(
            "PORTABLE_RECOVERY_COVERAGE_CONTRADICTION",
            assertThrows(IllegalArgumentException::class.java) {
                PortableRecoveryCoverage.verifyRestoreSource(unfinished)
            }.message
        )
    }

    @Test
    fun `a document without the coverage block is judged exactly as before`() {
        // Every snapshot already in a private archive directory predates this key. It must not become
        // unimportable because a new field is missing from it.
        PortableRecoveryCoverage.verifyRestoreSource(JSONObject().put("schema", 1).put("roomSchema", 4))
    }

    @Test
    fun `negative counts are refused rather than reported as nothing owed`() {
        assertThrows(IllegalArgumentException::class.java) { PortableRecoveryCoverage.of(-1, 0, 0) }
        assertThrows(IllegalArgumentException::class.java) { PortableRecoveryCoverage.Coverage(0, 0, -2) }
    }
}
