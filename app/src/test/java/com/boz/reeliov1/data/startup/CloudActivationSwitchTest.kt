package com.boz.reeliov1.data.startup

import com.boz.reeliov1.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * The activation switches are the only thing standing between a build and a real cloud project,
 * so they are asserted rather than trusted. These are the invariants a careless edit would break:
 *  - a configured cloud tuple is not an authorization: production activation is default-off and
 *    equals the explicit build input, never a compiled-in `true`;
 *  - staging activation is exactly the build flag, never a runtime decision;
 *  - the unit-test build is neither isolated nor production-activated, so no test can silently
 *    acquire a cloud target.
 */
class CloudActivationSwitchTest {
    @Test fun productionActivationIsDefaultOff() {
        assertFalse(BuildConfig.REELIO_PRODUCTION_ACTIVATION)
        assertFalse(AndroidCloudStartup.ALLOW_PRODUCTION_ACTIVATION)
    }

    @Test fun productionActivationMirrorsTheBuildFlag() {
        assertEquals(BuildConfig.REELIO_PRODUCTION_ACTIVATION, AndroidCloudStartup.ALLOW_PRODUCTION_ACTIVATION)
    }

    @Test fun stagingActivationMirrorsTheBuildFlag() {
        assertEquals(BuildConfig.REELIO_STAGING_ISOLATED, AndroidCloudStartup.ALLOW_STAGING_ACTIVATION)
    }

    @Test fun unitTestBuildIsNotIsolated() {
        assertFalse(BuildConfig.REELIO_STAGING_ISOLATED)
    }
}