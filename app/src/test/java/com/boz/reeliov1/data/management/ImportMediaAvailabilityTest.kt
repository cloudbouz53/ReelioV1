package com.boz.reeliov1.data.management

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class ImportMediaAvailabilityTest {
    @Test fun metadataOnlyArchiveMayProceed() {
        requireNoUnrestorableMedia(0)
    }

    @Test fun mediaArchiveFailsBeforeMetadataCommit() {
        try {
            requireNoUnrestorableMedia(1)
            fail("media must not be silently discarded")
        } catch (e: IllegalStateException) {
            assertEquals("IMPORT_MEDIA_RESTORATION_UNAVAILABLE", e.message)
        }
    }
}
