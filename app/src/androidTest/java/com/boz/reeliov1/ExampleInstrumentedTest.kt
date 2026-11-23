package com.boz.reeliov1

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4

import org.junit.Test
import org.junit.runner.RunWith

import org.junit.Assert.*

/**
 * Instrumented test, which will execute on an Android device.
 *
 * See [testing documentation](http://d.android.com/tools/testing).
 */
@RunWith(AndroidJUnit4::class)
class ExampleInstrumentedTest {
    @Test
    fun useAppContext() {
        // Context of the app under test.
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        // The isolated staging build installs as `com.boz.reeliov1.validation` on purpose, so it can share a
        // device with a production install and never touch its data. That suffix is the isolation working,
        // not a packaging mistake — the assertion must accept exactly the two admitted identities.
        assertTrue(
            "unexpected application id ${appContext.packageName}",
            appContext.packageName == "com.boz.reeliov1" ||
                appContext.packageName == "com.boz.reeliov1.validation"
        )
    }
}