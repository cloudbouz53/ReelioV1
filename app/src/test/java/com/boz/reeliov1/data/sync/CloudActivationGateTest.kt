package com.boz.reeliov1.data.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudActivationGateTest {

    private fun decide(
        configured: Boolean = true,
        uid: String? = "uid-1",
        records: Int = 0,
        migrated: Boolean = true
    ) = CloudActivationGate.decide(configured, uid, records, migrated)

    @Test
    fun unconfiguredBuildNeverTouchesTheCloud() {
        val activation = decide(configured = false, uid = "uid-1", records = 12)
        assertEquals(CloudActivation.NotConfigured, activation)
        assertTrue(activation.isOfflineOnly)
        assertFalse(activation.allowsRoom)
    }

    @Test
    fun signedOutWithExistingLocalDataMustNotMintAnAnonymousIdentity() {
        val activation = decide(uid = null, records = 42)
        assertEquals(CloudActivation.LocalDataWithoutAccount(42), activation)
        // The decisive property: nothing that would let a fresh anonymous principal adopt the data.
        assertFalse(activation.allowsRoom)
        assertFalse(activation.isOfflineOnly)
    }

    @Test
    fun signedOutWithNoLocalDataMayOfferSignIn() {
        assertEquals(CloudActivation.SignInRequired, decide(uid = null, records = 0))
    }

    @Test
    fun blankUidIsTreatedAsSignedOut() {
        assertEquals(CloudActivation.SignInRequired, decide(uid = "   ", records = 0))
        assertEquals(CloudActivation.LocalDataWithoutAccount(3), decide(uid = "", records = 3))
    }

    @Test
    fun migrationIsRequiredOnlyWhenThereIsSomethingToMigrate() {
        assertEquals(CloudActivation.MigrationRequired("uid-1", 7), decide(records = 7, migrated = false))
        // Fresh device, nothing local: pull from the cloud instead of migrating nothing.
        assertEquals(CloudActivation.Ready("uid-1"), decide(records = 0, migrated = false))
        assertEquals(CloudActivation.Ready("uid-1"), decide(records = 7, migrated = true))
    }

    @Test
    fun onlyReadyAllowsTheRoomBackedCloudPath() {
        listOf(
            decide(configured = false),
            decide(uid = null, records = 0),
            decide(uid = null, records = 5),
            decide(records = 5, migrated = false)
        ).forEach { assertFalse("$it", it.allowsRoom) }
        assertTrue(decide(records = 5, migrated = true).allowsRoom)
    }

    @Test
    fun readyCarriesTheUidThatOwnsTheSession() {
        assertEquals("uid-1", (decide(records = 2) as CloudActivation.Ready).uid)
    }

    @Test
    fun negativeRecordCountIsAProgrammingError() {
        assertThrows(IllegalArgumentException::class.java) {
            CloudActivationGate.decide(true, "uid-1", -1, true)
        }
    }
}
