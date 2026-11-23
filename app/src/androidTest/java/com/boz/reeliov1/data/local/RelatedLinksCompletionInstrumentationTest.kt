package com.boz.reeliov1.data.local

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.boz.reeliov1.data.library.DetectedLink
import com.boz.reeliov1.data.library.LanguageResult
import com.boz.reeliov1.data.library.LinkDetection
import com.boz.reeliov1.data.library.LinkKind
import com.boz.reeliov1.data.library.LinkOrigin
import com.boz.reeliov1.data.library.RelatedLinksCodec
import com.boz.reeliov1.data.library.RelatedLinksStorage
import com.boz.reeliov1.data.processing.BilingualResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Detected links are written with the completed result in the same transaction. */
@RunWith(AndroidJUnit4::class)
class RelatedLinksCompletionInstrumentationTest : RoomTestBase() {
    private val request = "00000000-0000-4000-8000-000000000707"
    private val url = "https://example.com/owned"
    private val backendId = "00000000-0000-4000-8000-000000000708"
    private fun candidate(id: String = request) = """{"id":"$id","schema_version":1,"revision":1,"identity":{"platform":"YOUTUBE","platform_content_id":"owned","canonical_identity":"YOUTUBE:owned","content_type":"video","original_url":"$url","canonical_url":"$url","aliases":[]},"metadata":{"title":"Private AI title"},"media":{},"transcript":{"text":"Private transcript","segments":[]},"processing":{"status":"completed","version":1,"started_at":"2026-11-01T00:00:00Z","completed_at":"2026-11-01T00:01:00Z","ar":{"explanation":"شرح","summary":"ملخص","key_points":["نقطة"]},"en":{"explanation":"Private explanation","summary":"Private summary","key_points":["Point"]}},"created_at":"2026-11-01T00:00:00Z","updated_at":"2026-11-01T00:01:00Z","notes":[]}"""

    private fun labels(links: List<DetectedLink>?) = BilingualResult(
        LanguageResult("شرح", "ملخص", listOf("نقطة")), LanguageResult("Explanation", "Summary", listOf("Point")), "m", links = links
    )

    private suspend fun commitWith(links: List<DetectedLink>?, useLabels: Boolean = true): ReelEntity {
        val db = memoryDb()
        FirebaseSyncStore(db, U1, "g").activate()
        val store = RoomCompletionStore(db, U1, "g")
        val owner = store.begin(request, url)
        store.stage(owner, candidate())
        if (useLabels) store.commit(owner, backendId, labels(links)) else store.commit(owner, backendId)
        return db.libraryDao().reel(U1, request)!!
    }

    @Test fun detectedLinksAreStoredWithDetectionDoneAndTheSyncStateIsUntouched() = runBlocking {
        val row = commitWith(listOf(DetectedLink("https://github.com/acme/widget", LinkKind.GITHUB), DetectedLink("https://widget.dev", LinkKind.WEBSITE)))
        val decoded = RelatedLinksCodec.decode(row.linksJson)
        assertEquals(null, decoded.errorCode)
        assertEquals(LinkDetection.DONE, decoded.links.detection)
        assertEquals(listOf("https://github.com/acme/widget", "https://widget.dev"), decoded.links.items.map { it.url })
        assertTrue(decoded.links.items.all { it.origin == LinkOrigin.DETECTED })
        assertEquals(LinkKind.GITHUB, decoded.links.items.first().kind)
        assertEquals(SyncStates.PENDING, row.syncState) // the completion path's existing state; links do not change it
    }

    @Test fun detectionThatFoundNothingIsRecordedAsDone() = runBlocking {
        val decoded = RelatedLinksCodec.decode(commitWith(emptyList()).linksJson)
        assertEquals(LinkDetection.DONE, decoded.links.detection)
        assertTrue(decoded.links.items.isEmpty())
    }

    @Test fun aResultWithoutADetectionRecordStaysNotAnalyzed() = runBlocking {
        assertEquals(RelatedLinksStorage.NOT_RUN_JSON, commitWith(null).linksJson)
        assertEquals(RelatedLinksStorage.NOT_RUN_JSON, commitWith(null, useLabels = false).linksJson)
    }
}
