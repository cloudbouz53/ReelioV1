@file:Suppress("DEPRECATION")
package com.boz.reeliov1

import com.boz.reeliov1.data.FakeCredentialOwner
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.*
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.processing.*
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.FixMethodOrder
import org.junit.runners.MethodSorters
import org.junit.runner.RunWith

/** Synthetic credentials in separate encrypted preferences; never reads a user's saved credential. */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class CredentialSecurityInstrumentationTest {
    private val target get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val context: Context get() = object : ContextWrapper(target) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            super.getSharedPreferences("credential_regression_$name", mode)
        override fun deleteSharedPreferences(name: String): Boolean =
            super.deleteSharedPreferences("credential_regression_$name")
    }
    private val prefsFile get() = File(target.applicationInfo.dataDir,
        "shared_prefs/credential_regression_reelio_secure_credentials.xml")
    private val secret = "synthetic-credential-test-value-0001"

    @Test fun unavailableSecureStorageMustNeverPretendToSave() {
        val unavailable = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                throw IllegalStateException("Synthetic secure storage unavailable")
            }
        }
        val store = EncryptedCredentialStore(unavailable, FakeCredentialOwner("test-uid"))
        var failed = false
        try { store.setOpenRouterApiKey(secret, "test-uid") }
        catch (_: CredentialStorageException) { failed = true }
        assertTrue("Secure storage failure must be reported instead of accepting a memory-only key", failed)
    }

    @Test fun encryptedSaveReloadAndBlankPreservation() {
        val legacy = encryptedPreferences()
        legacy.edit().putString("key_groq_api", "synthetic-retired").commit()
        val store = EncryptedCredentialStore(context, FakeCredentialOwner("test-uid"))
        try {
            store.setOpenRouterApiKey("  $secret  ", "test-uid")
            store.setOpenRouterApiKey(" \n\t ", "test-uid")
            val reloaded = EncryptedCredentialStore(context, FakeCredentialOwner("test-uid"))
            assertTrue(reloaded.current()?.key.orEmpty() == secret)
            assertTrue(reloaded.isOpenRouterConfigured())
            assertFalse(legacy.contains("key_groq_api"))
            val disk = prefsFile.readText()
            assertFalse(disk.contains(secret))
            assertFalse(disk.contains("key_openrouter_api"))
            store.clearOpenRouterApiKey("test-uid")
            assertFalse(EncryptedCredentialStore(context, FakeCredentialOwner("test-uid")).isOpenRouterConfigured())
        } finally { store.clearOpenRouterApiKey("test-uid") }
    }

    @Test fun unreadableCiphertextIsReportedAndNeverDeleted() {
        val store = EncryptedCredentialStore(context, FakeCredentialOwner("test-uid"))
        store.setOpenRouterApiKey(secret, "test-uid")
        val raw = context.getSharedPreferences("reelio_secure_credentials", Context.MODE_PRIVATE)
        val encryptedKey = raw.all.keys.single { !it.startsWith("__androidx_security_crypto_") }
        val originalBlob = raw.getString(encryptedKey, null)
        try {
            raw.edit().putString(encryptedKey, "corrupt-synthetic-ciphertext").commit()
            val before = prefsFile.readBytes()
            var failed = false
            try { EncryptedCredentialStore(context, FakeCredentialOwner("test-uid")).current()?.key.orEmpty() }
            catch (_: CredentialStorageException) { failed = true }
            assertTrue(failed)
            assertTrue(before.contentEquals(prefsFile.readBytes()))
        } finally {
            raw.edit().putString(encryptedKey, originalBlob).commit()
            store.clearOpenRouterApiKey("test-uid")
        }
    }

    // Invoke these two methods in separate am instrument invocations to prove a real process restart.
    @Test fun processA_saveForRestart() {
        EncryptedCredentialStore(context, FakeCredentialOwner("test-uid")).setOpenRouterApiKey(secret, "test-uid")
        assertFalse(prefsFile.readText().contains(secret))
    }

    @Test fun processB_reloadForSettingsAndProcessing() = runBlocking {
        val reloaded = EncryptedCredentialStore(context, FakeCredentialOwner("test-uid"))
        assertTrue("A new process must reload the synthetic credential", reloaded.current()?.key.orEmpty() == secret)
        val preferences = object : SettingsPreferences {
            override val themeMode = flowOf(ThemeMode.SYSTEM)
            override val appLanguage = flowOf(AppLanguage.ENGLISH)
            override suspend fun setThemeMode(mode: ThemeMode) = Unit
            override suspend fun setAppLanguage(language: AppLanguage) = Unit
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val settings = SettingsViewModel(target.applicationContext as Application, preferences, reloaded)
            assertTrue(settings.uiState.value.isOpenRouterConfigured)
            assertTrue(settings.uiState.value.openRouterKey.isEmpty())
        }
        var acquired = false
        val directory = File(target.cacheDir, "credential-regression-completed").apply { mkdirs() }
        try {
            // Acquisition fails before any completion, so the handoff only has to admit the attempt.
            val handoff = object : CompletionHandoff {
                override suspend fun begin(requestId: String, url: String) =
                    DataResult.Success(CompletionOwner("test-uid", "credential-regression", requestId, url))
                override suspend fun authorize(owner: CompletionOwner) = true
                override suspend fun stage(owner: CompletionOwner, entry: CompletedReel) = DataResult.Success(Unit)
                override suspend fun completed(owner: CompletionOwner): DataResult<ProcessingJob?> = DataResult.Success(null)
                override suspend fun commit(owner: CompletionOwner, entry: CompletedReel, acknowledgement: ProcessingJob) =
                    DataResult.Failure(DataFailure.PERSISTENCE, retryable = false)
            }
            val processing = RemoteProcessingRepository(
                credentialStore = EncryptedCredentialStore(context, FakeCredentialOwner("test-uid")),
                completionHandoff = handoff, completionSink = RoomCompletionSink(handoff),
                completed = CompletedReelStore(directory),
                acquisition = MediaAcquisition { _, _ -> acquired = true; throw IOException("Synthetic stop before providers") },
                log = {},
            )
            val result = processing.submitProcessing("https://www.instagram.com/reel/Synthetic/", UUID.randomUUID().toString())
            assertTrue("Persisted credential must pass the repository's key gate", acquired)
            assertTrue(result is DataResult.Failure && result.reason == DataFailure.MEDIA_UNAVAILABLE)
            assertNull(processing.lastError)
        } finally {
            reloaded.clearOpenRouterApiKey("test-uid")
            directory.deleteRecursively()
        }
    }

    private fun storeFor(owner: FakeCredentialOwner) = EncryptedCredentialStore(context, owner)

    @Test fun accountsAreIsolatedAndRestartRestoresEachKey() {
        val owner = FakeCredentialOwner("uid-A")
        val a = storeFor(owner)
        try {
            a.setOpenRouterApiKey("synthetic-KA", "uid-A")
            owner.uid = "uid-B"
            assertEquals("", a.current()?.key)
            a.setOpenRouterApiKey("synthetic-KB", "uid-B")
            val restarted = storeFor(owner)
            assertEquals("synthetic-KB", restarted.current()?.key)
            owner.uid = "uid-A"
            assertEquals("synthetic-KA", restarted.current()?.key)
            owner.uid = null
            assertNull(restarted.current())
            var rejected = false
            try { restarted.setOpenRouterApiKey("synthetic-KX", "uid-A") } catch (_: CredentialOwnerChangedException) { rejected = true }
            assertTrue(rejected)
            owner.uid = "uid-B"
            a.clearOpenRouterApiKey("uid-B")
            owner.uid = "uid-A"
            assertEquals("synthetic-KA", a.current()?.key)
        } finally {
            for (uid in listOf("uid-A", "uid-B")) { owner.uid = uid; runCatching { a.clearOpenRouterApiKey(uid) } }
        }
    }

    @Test fun legacyUnscopedKeyIsRemovedWhileScopedKeysSurvive() {
        val owner = FakeCredentialOwner("uid-A")
        storeFor(owner).setOpenRouterApiKey("synthetic-KA", "uid-A")
        val raw = encryptedPreferences()
        try {
            raw.edit().putString("key_openrouter_api", "synthetic-legacy").commit()
            owner.uid = "uid-B"
            val reopened = storeFor(owner)
            assertEquals("legacy key is never given to the signed-in account", "", reopened.current()?.key)
            assertFalse(raw.contains("key_openrouter_api"))
            assertFalse(raw.all.values.contains("synthetic-legacy"))
            owner.uid = "uid-A"
            assertEquals("synthetic-KA", storeFor(owner).current()?.key)
        } finally { storeFor(owner).clearOpenRouterApiKey("uid-A") }
    }

    @Test fun keyIsNotWrittenToLogcat() {
        val owner = FakeCredentialOwner("uid-A")
        val marker = "synthetic-logcat-probe-key"
        val store = storeFor(owner)
        try {
            store.setOpenRouterApiKey(marker, "uid-A")
            store.current()
            val log = Runtime.getRuntime().exec(arrayOf("logcat", "-d")).inputStream.bufferedReader().readText()
            assertFalse(log.contains(marker))
        } finally { store.clearOpenRouterApiKey("uid-A") }
    }

    private fun encryptedPreferences() = EncryptedSharedPreferences.create(
        context, "reelio_secure_credentials",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )
}
