package com.boz.reeliov1.data.staging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * I2 target-binding equality. These prove the exact-tuple gate rejects any mismatch between what the
 * build is bound to and what the owner approved for the run — the premise of "validation cannot
 * accidentally reach a wrong project/Worker/app".
 */
class CloudTargetBindingTest {

    private fun binding(
        projectId: String = "reelio-staging-pi-01",
        projectNumber: String = "123456789012",
        firebaseAppId: String = "1:123456789012:android:aaaaaaaaaaaaaaaa",
        workerOrigin: String = "https://reelio-r2-staging-pi-01.reelio-pi.workers.dev",
        packageName: String = StagingTargetPolicy.APPROVED_PACKAGE,
    ) = CloudTargetBinding.Binding(projectId, projectNumber, firebaseAppId, workerOrigin, packageName)

    @Test
    fun equalBindingsValidate() {
        assertNull(CloudTargetBinding.validate(binding(), binding()))
    }

    @Test
    fun everyFieldIsCompared() {
        assertEquals("PROJECT_ID_MISMATCH", CloudTargetBinding.validate(binding(projectId = "reelio"), binding()))
        assertEquals("PROJECT_NUMBER_MISMATCH", CloudTargetBinding.validate(binding(projectNumber = "999999999999"), binding()))
        assertEquals("APP_ID_MISMATCH", CloudTargetBinding.validate(binding(firebaseAppId = "1:123456789012:android:bbbbbbbbbbbbbbbb"), binding()))
        assertEquals("WORKER_ORIGIN_MISMATCH", CloudTargetBinding.validate(binding(workerOrigin = "https://other.workers.dev"), binding()))
        assertEquals("PACKAGE_MISMATCH", CloudTargetBinding.validate(binding(packageName = "com.boz.reeliov1"), binding()))
    }

    @Test
    fun aProductionProjectIsNeverApproved() {
        // A tuple produced for `reelio` (production) must refuse even when the two bindings are equal.
        assertEquals(
            "PRODUCTION_PROJECT",
            CloudTargetBinding.validate(binding(projectId = StagingTargetPolicy.PRODUCTION_PROJECT_ID), binding(projectId = StagingTargetPolicy.PRODUCTION_PROJECT_ID))
        )
    }
}