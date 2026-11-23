package com.boz.reeliov1.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Runs the same account-isolation contract against both store implementations. */
abstract class CredentialStoreContract {
    protected val owner = FakeCredentialOwner()
    /** A new store instance over the same backing data, as after a process restart. */
    protected abstract fun newStore(): CredentialStore

    private val store by lazy { newStore() }

    private fun keyOf(s: CredentialStore = store) = s.current()?.key

    @Test
    fun initialValueIsNotConfigured() {
        owner.uid = "A"
        assertEquals("", keyOf())
        assertFalse(store.isOpenRouterConfigured())
        assertFalse(store.isProcessingConfigured())
    }

    @Test
    fun saveAndRestoreOpenRouterApiKey() {
        owner.uid = "A"
        store.setOpenRouterApiKey("sk-or-v1-test_1234567890abcdef", "A")
        assertEquals("sk-or-v1-test_1234567890abcdef", keyOf())
        assertTrue(store.isOpenRouterConfigured())
        assertTrue(store.isProcessingConfigured())
    }

    @Test
    fun whitespaceIsTrimmedAndBlankPreservesExistingKey() {
        owner.uid = "A"
        store.setOpenRouterApiKey("   \n\tsk-or-key\n   ", "A")
        store.setOpenRouterApiKey("   ", "A")
        assertEquals("sk-or-key", keyOf())
    }

    @Test
    fun twoAccountsKeepIndependentKeys() {
        owner.uid = "A"; store.setOpenRouterApiKey("KA", "A")
        owner.uid = "B"; store.setOpenRouterApiKey("KB", "B")
        assertEquals("KB", keyOf())
        owner.uid = "A"
        assertEquals("KA", keyOf())
    }

    @Test
    fun clearingAffectsOnlyTheCaller() {
        owner.uid = "A"; store.setOpenRouterApiKey("KA", "A")
        owner.uid = "B"; store.setOpenRouterApiKey("KB", "B")
        store.clearOpenRouterApiKey("B")
        assertFalse(store.isOpenRouterConfigured())
        owner.uid = "A"
        assertEquals("KA", keyOf())
    }

    @Test
    fun signedOutReadsNothingAndRejectsWritesWithoutChange() {
        owner.uid = "A"; store.setOpenRouterApiKey("KA", "A")
        owner.uid = null
        assertNull(store.current())
        assertFalse(store.isOpenRouterConfigured())
        assertRejected { store.setOpenRouterApiKey("KX", "A") }
        assertRejected { store.clearOpenRouterApiKey("A") }
        owner.uid = "A"
        assertEquals("KA", keyOf())
    }

    @Test
    fun expectedUidMismatchIsRejectedWithoutChange() {
        owner.uid = "B"
        assertRejected { store.setOpenRouterApiKey("KA", "A") }
        assertEquals("", keyOf())
        owner.uid = "A"
        assertEquals("", keyOf())
        owner.uid = "A"; store.setOpenRouterApiKey("KA", "A")
        owner.uid = "B"
        assertRejected { store.clearOpenRouterApiKey("A") }
        owner.uid = "A"
        assertEquals("KA", keyOf())
    }

    @Test
    fun ownerChangingDuringReadYieldsNothing() {
        owner.uid = "A"; store.setOpenRouterApiKey("KA", "A")
        var reads = 0
        owner.onRead = { if (++reads == 2) owner.uid = "B" }
        assertNull(store.current())
    }

    @Test
    fun ownerChangingAfterCommitIsReported() {
        owner.uid = "A"
        var reads = 0
        // Reads: before-check, post-check. Flip after the first so the post-commit check fails.
        owner.onRead = { if (++reads == 2) owner.uid = "B" }
        assertRejected { store.setOpenRouterApiKey("KA", "A") }
        owner.onRead = null
        owner.uid = "A"
        assertEquals("the key stays in the account that wrote it", "KA", keyOf())
        owner.uid = "B"
        assertEquals("", keyOf())
    }

    @Test
    fun keySurvivesRestartPerAccount() {
        owner.uid = "A"; store.setOpenRouterApiKey("KA", "A")
        owner.uid = "B"; store.setOpenRouterApiKey("KB", "B")
        val restarted = newStore()
        assertEquals("KB", restarted.current()?.key)
        owner.uid = "A"
        assertEquals("KA", restarted.current()?.key)
    }

    @Test
    fun anonymousUidKeepsItsKeyAfterLinkingButAnotherUidDoesNot() {
        owner.uid = "anon-U"; store.setOpenRouterApiKey("K", "anon-U")
        // Linking keeps the uid, so nothing changes for it.
        assertEquals("K", keyOf())
        owner.uid = "existing-A"
        assertEquals("", keyOf())
    }

    @Test
    fun ownedCredentialStringNeverContainsTheKey() {
        owner.uid = "A"; store.setOpenRouterApiKey("super-secret-key", "A")
        val text = store.current().toString()
        assertFalse(text.contains("super-secret-key"))
    }

    @Test
    fun errorMessageHasNeitherKeyNorUid() {
        owner.uid = "uid-of-someone-else"
        try { store.setOpenRouterApiKey("secret-key-material", "uid-of-A"); fail("expected rejection") }
        catch (e: CredentialOwnerChangedException) {
            assertFalse(e.message.orEmpty().contains("secret-key-material"))
            assertFalse(e.message.orEmpty().contains("uid-of"))
        }
    }

    private fun assertRejected(block: () -> Unit) {
        try { block(); fail("expected CredentialOwnerChangedException") } catch (_: CredentialOwnerChangedException) { }
    }
}

class InMemoryCredentialStoreTest : CredentialStoreContract() {
    private var shared: InMemoryCredentialStore? = null
    override fun newStore(): CredentialStore = shared ?: InMemoryCredentialStore(owner).also { shared = it }
}

class EncryptedCredentialStoreTest : CredentialStoreContract() {
    private val prefs = MemoryPreferences()
    override fun newStore(): CredentialStore = EncryptedCredentialStore(owner) { prefs }

    @Test
    fun legacyUnscopedKeyIsRemovedAndNeverAssigned() {
        prefs.values["key_openrouter_api"] = "legacy-key"
        owner.uid = "B"
        val store = newStore()
        assertEquals("", store.current()?.key)
        assertFalse(store.isOpenRouterConfigured())
        assertFalse(prefs.values.containsKey("key_openrouter_api"))
        assertFalse(prefs.values.values.contains("legacy-key"))
    }

    @Test
    fun legacyRemovalLeavesScopedKeysAlone() {
        owner.uid = "A"
        newStore().setOpenRouterApiKey("KA", "A")
        prefs.values["key_openrouter_api"] = "legacy-key"
        val store = newStore()
        assertEquals("KA", store.current()?.key)
        assertFalse(prefs.values.containsKey("key_openrouter_api"))
    }

    @Test
    fun secondOpenIsANoOp() {
        prefs.values["key_openrouter_api"] = "legacy-key"
        owner.uid = "A"
        newStore().setOpenRouterApiKey("KA", "A")
        val snapshot = prefs.values.toMap()
        newStore().current()
        assertEquals(snapshot, prefs.values.toMap())
    }

    @Test
    fun failedRetireCommitIsReportedAndNoAccountGetsTheLegacyKey() {
        prefs.values["key_openrouter_api"] = "legacy-key"
        prefs.failCommits = true
        owner.uid = "B"
        val store = newStore()
        try { store.current(); fail("expected CredentialStorageException") } catch (_: CredentialStorageException) { }
        assertEquals("legacy-key", prefs.values["key_openrouter_api"])
        assertFalse(prefs.values.keys.any { it.contains(".uid.") })
    }

    @Test
    fun failedDiskCommitIsReportedAndDoesNotFallBackToMemory() {
        owner.uid = "A"
        val store = newStore()
        store.current()
        prefs.failCommits = true
        try { store.setOpenRouterApiKey("synthetic-disk-failure", "A"); fail("expected failure") }
        catch (failure: CredentialStorageException) {
            assertTrue(failure.cause == null)
            assertFalse(failure.message.orEmpty().contains("synthetic-disk-failure"))
        }
        prefs.failCommits = false
        assertFalse(store.isOpenRouterConfigured())
    }

    @Test
    fun retiredProviderCredentialsAreScheduledForRemoval() {
        assertTrue(EncryptedCredentialStore.RETIRED_KEYS.containsAll(
            listOf("key_groq_api", "key_elevenlabs_api", "key_openrouter_api")))
    }
}
