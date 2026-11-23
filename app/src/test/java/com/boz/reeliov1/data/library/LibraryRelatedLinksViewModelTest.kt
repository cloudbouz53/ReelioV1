package com.boz.reeliov1.data.library

import androidx.lifecycle.ViewModelStore
import com.boz.reeliov1.data.local.importer.LegacyFixtures
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryRelatedLinksViewModelTest {
    private class FakeRepo(var reel: Reel, base: LibraryRepository = FakeLibraryRepository()) :
        LibraryDetailsRepository, RelatedLinksRepository, LibraryRepository by base {
        var result: LinkEditResult? = null
        val calls = mutableListOf<String>()
        override val mirrorsRemote = false
        override suspend fun localSnapshot(): LocalLibrarySnapshot? = null
        override suspend fun clearLocal() {}
        override suspend fun synchronizeLocal(): DataResult<LocalLibrarySnapshot> = DataResult.Failure(DataFailure.CONFIGURATION)
        override suspend fun loadReel(id: String): DataResult<Reel> = DataResult.Success(reel)
        override suspend fun lookupAliases(aliases: List<String>): DataResult<List<String>> = DataResult.Success(emptyList())
        override suspend fun saveNote(reelId: String, noteId: String, text: String): DataResult<List<ReelNote>> = DataResult.Success(emptyList())
        override suspend fun deleteNote(reelId: String, noteId: String): DataResult<List<ReelNote>> = DataResult.Success(emptyList())
        override suspend fun addRelatedLink(reelId: String, rawUrl: String): LinkEditResult {
            calls += "add:$reelId:$rawUrl"; return result!!
        }
        override suspend fun deleteRelatedLink(reelId: String, linkId: String): LinkEditResult {
            calls += "delete:$reelId:$linkId"; return result!!
        }
    }

    private val store = ViewModelStore()
    private val reelId = LegacyFixtures.uuid(1)
    private val link = RelatedLink("l1", "https://widget.dev", LinkKind.WEBSITE, LinkOrigin.USER, 1L)
    private lateinit var repo: FakeRepo

    @Before fun setup() { Dispatchers.setMain(StandardTestDispatcher()); repo = FakeRepo(LegacyFixtures.reel(1)) }
    @After fun cleanup() { store.clear(); Dispatchers.resetMain() }

    private fun loadedVm(): LibraryViewModel = LibraryViewModel(repo).also {
        store.put("vm", it); it.loadReelDetails(reelId)
    }

    @Test fun addSuccessReplacesTheShownLinksAndReportsDone() = runTest {
        val vm = loadedVm(); advanceUntilIdle()
        val links = RelatedLinks(LinkDetection.NOT_RUN, listOf(link))
        repo.result = LinkEditResult.Done(links)
        var reported: LinkEditResult? = null
        vm.addRelatedLink(reelId, "https://widget.dev") { reported = it }; advanceUntilIdle()
        assertEquals(links, vm.reelDetails.value.reel?.links)
        assertEquals(LinkEditResult.Done(links), reported)
        assertFalse(vm.reelDetails.value.isSavingLink)
        assertEquals(listOf("add:$reelId:https://widget.dev"), repo.calls)
    }

    @Test fun typedRejectionKeepsTheShownLinksAndIsReported() = runTest {
        val vm = loadedVm(); advanceUntilIdle()
        repo.result = LinkEditResult.Rejected(LinkFailure.DUPLICATE)
        var reported: LinkEditResult? = null
        vm.addRelatedLink(reelId, "https://widget.dev") { reported = it }; advanceUntilIdle()
        assertEquals(LinkEditResult.Rejected(LinkFailure.DUPLICATE), reported)
        assertTrue(vm.reelDetails.value.reel?.links?.items?.isEmpty() == true)
    }

    @Test fun deleteSuccessUpdatesTheShownLinks() = runTest {
        val vm = loadedVm(); advanceUntilIdle()
        repo.result = LinkEditResult.Done(RelatedLinks(LinkDetection.DONE, listOf(link)))
        vm.addRelatedLink(reelId, "https://widget.dev"); advanceUntilIdle()
        repo.result = LinkEditResult.Done(RelatedLinks(LinkDetection.DONE))
        vm.deleteRelatedLink(reelId, "l1"); advanceUntilIdle()
        assertTrue(vm.reelDetails.value.reel?.links?.items?.isEmpty() == true)
        assertEquals("delete:$reelId:l1", repo.calls.last())
    }

    @Test fun editForAnotherReelIsIgnored() = runTest {
        val vm = loadedVm(); advanceUntilIdle()
        repo.result = LinkEditResult.Done(RelatedLinks(LinkDetection.DONE, listOf(link)))
        var reported: LinkEditResult? = null
        vm.addRelatedLink(LegacyFixtures.uuid(2), "https://widget.dev") { reported = it }; advanceUntilIdle()
        assertEquals(LinkEditResult.Failed(DataFailure.NOT_FOUND), reported)
        assertTrue(repo.calls.isEmpty())
    }

    @Test fun repositoryWithoutTheCapabilityReportsConfigurationFailure() = runTest {
        val plain = FakeLibraryRepository()
        val vm = LibraryViewModel(plain).also { store.put("vm", it) }
        var reported: LinkEditResult? = null
        vm.addRelatedLink(reelId, "https://widget.dev") { reported = it }; advanceUntilIdle()
        assertEquals(LinkEditResult.Failed(DataFailure.CONFIGURATION), reported)
    }

    @Test fun thrownRepositoryErrorBecomesAFailureAndClearsTheSavingFlag() = runTest {
        val vm = loadedVm(); advanceUntilIdle()
        repo.result = null // the fake dereferences it and throws
        var reported: LinkEditResult? = null
        vm.addRelatedLink(reelId, "https://widget.dev") { reported = it }; advanceUntilIdle()
        assertTrue(reported is LinkEditResult.Failed)
        assertFalse(vm.reelDetails.value.isSavingLink)
    }
}
