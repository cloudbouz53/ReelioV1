package com.boz.reeliov1.data.local

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.management.performScopedFilesystemCleanup
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ResetStagingIsolationInstrumentationTest {
    @Test
    fun resetRetainsUnattributedAndConcurrentStaging() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        assertTrue(app.packageName.endsWith(".validation"))
        val id = UUID.randomUUID().toString()
        val root = File(app.noBackupFilesDir, "stage7f-import-staging")
        val first = File(root, "first-$id").apply { mkdirs() }
        val second = File(root, "second-$id").apply { mkdirs() }
        val cache = File(app.cacheDir, "user-$id").apply { mkdirs() }
        try {
            File(first, "content").writeText("first")
            File(second, "content").writeText("second")
            File(cache, "cache").writeText("cache")
            performScopedFilesystemCleanup(app, id)
            assertEquals("first", File(first, "content").readText())
            assertEquals("second", File(second, "content").readText())
            assertFalse(cache.exists())
        } finally {
            first.deleteRecursively()
            second.deleteRecursively()
            cache.deleteRecursively()
        }
    }
}
