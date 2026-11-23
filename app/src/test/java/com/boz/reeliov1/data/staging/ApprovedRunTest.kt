package com.boz.reeliov1.data.staging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * I2 approved-run lease parser. A malformed, foreign or partial lease must parse to null — the exact
 * "no approval" state the startup fence refuses — never to a half-admitted run.
 */
class ApprovedRunTest {

    private fun json(
        allowedUids: String = """["phasei_run_a", "phasei_run_b"]""",
        notBefore: Long = 1_000_000,
        notAfter: Long = 2_000_000,
    ) = """
        {
          "schemaVersion": 1,
          "targetHash": "abc123",
          "runId": "run-2026-11-14-a",
          "allowedUids": $allowedUids,
          "deviceIdentity": "SERIAL-A",
          "grantHash": "granthash",
          "notBeforeEpochMs": $notBefore,
          "notAfterEpochMs": $notAfter
        }
    """.trimIndent()

    @Test
    fun parsesAValidLease() {
        val run = ApprovedRun.parse(json())
        assertNotNull(run)
        assertEquals(setOf("phasei_run_a", "phasei_run_b"), run!!.allowedUids)
        assertTrue(run.validAt(1_500_000))
        assertTrue(run.admitsUid("phasei_run_a"))
        assertFalse(run.admitsUid("phasei_foreign"))
    }

    @Test
    fun theValidityWindowIsClosedAtBothBoundaries() {
        val run = ApprovedRun.parse(json())!!
        assertFalse(run.validAt(999_999))
        assertFalse(run.validAt(2_000_001))
        assertTrue(run.validAt(1_000_000))
        assertTrue(run.validAt(2_000_000))
    }

    @Test
    fun malformedAndForeignLeasesRefused() {
        assertNull(ApprovedRun.parse("{}"))
        assertNull(ApprovedRun.parse(""))
        assertNull(ApprovedRun.parse("not json"))
        // Missing a required key.
        assertNull(ApprovedRun.parse(json().replace("\"grantHash\": \"granthash\",", "")))
        // Extra key.
        assertNull(ApprovedRun.parse(json().replace("}", "\"borrowed\": 1, }")))
        // Empty allowedUids.
        assertNull(ApprovedRun.parse(json(allowedUids = "[]")))
        // Malformed epoch.
        assertNull(ApprovedRun.parse(json().replace(""""notBeforeEpochMs": 1000000""", """"notBeforeEpochMs": "later"""")))
    }

    @Test
    fun anInvertedWindowAdmitsNoInstant() {
        // notAfter before notBefore parses, but the empty interval admits no instant — so an expired /
        // time-inverted lease is never reusable.
        val inverted = ApprovedRun.parse(json(notBefore = 2_000_000, notAfter = 1_000_000))
        assertNotNull(inverted)
        assertFalse(inverted!!.validAt(1_500_000))
        assertFalse(inverted.validAt(2_000_000))
    }

    @Test
    fun blankIdentifiersAndTypeConfusedFieldsAreRefused() {
        // A blank target hash or run id must not parse as "approved", and a future schema / non-string
        // identifier must be refused rather than coerced.
        assertNull(ApprovedRun.parse(json().replace("\"targetHash\": \"abc123\"", "\"targetHash\": \"\"")))
        assertNull(ApprovedRun.parse(json().replace("\"runId\": \"run-2026-11-14-a\"", "\"runId\": 5")))
        assertNull(ApprovedRun.parse(json().replace("\"schemaVersion\": 1", "\"schemaVersion\": 2")))
        // String-encoded epochs are type-confused and refused (they are JSON numbers).
        assertNull(ApprovedRun.parse(json().replace(""""notBeforeEpochMs": 1000000""", """"notBeforeEpochMs": "1000000"""")))
    }
}