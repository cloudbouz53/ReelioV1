package com.boz.reeliov1.data.local.importer

import com.boz.reeliov1.data.library.ContentType
import com.boz.reeliov1.data.library.LanguageResult
import com.boz.reeliov1.data.library.LocalLibrarySnapshot
import com.boz.reeliov1.data.library.MediaReference
import com.boz.reeliov1.data.library.MediaState
import com.boz.reeliov1.data.library.Platform
import com.boz.reeliov1.data.library.ProcessingStatus
import com.boz.reeliov1.data.library.R2Reference
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.ReelIdentity
import com.boz.reeliov1.data.library.ReelMedia
import com.boz.reeliov1.data.library.ReelMetadata
import com.boz.reeliov1.data.library.ReelNote
import com.boz.reeliov1.data.library.ReelProcessing
import com.boz.reeliov1.data.library.Transcript
import com.boz.reeliov1.data.library.TranscriptSegment
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The legacy snapshot is the only thing standing between an existing installation and data loss, so its
 * writer and reader must be exact inverses. This test exercises the *file* boundary (serialise → parse)
 * rather than the in-memory model, and covers the fields a migration would otherwise silently drop:
 * per-language AI output, the transcript and the persisted R2 reference.
 */
class SnapshotRoundTripTest {

    private val rich = Reel(
        id = "00000000-0000-4000-8000-000000000001",
        identity = ReelIdentity(
            Platform.YOUTUBE, "yt1", "youtube:1", ContentType.VIDEO,
            "https://example.com/v/1", "https://example.com/c/1", listOf("https://example.com/alias/1")
        ),
        metadata = ReelMetadata(title = "Rich reel", description = "desc", durationMs = 61_000L),
        media = ReelMedia(
            video = MediaReference(
                state = MediaState.PERSISTED,
                persistent = R2Reference(
                    objectKey = "u/0123456789abcdef0123456789abcdef/video/rich-one.mp4", mimeType = "video/mp4",
                    sizeBytes = 1_048_576L, persistedAt = "2026-10-25T12:00:00Z",
                    // SHA-256 of "Reelio public synthetic R2 fixture".
                    sha256 = "de274e5d4dd803e73c9c9da2d02e8c4c5d6a173a89222f4758965f5e9bbb6f95"
                )
            )
        ),
        transcript = Transcript(
            text = "full transcript body", language = "ar", provider = "groq",
            providerModel = "whisper-large-v3",
            startedAt = "2026-10-25T12:00:00Z", completedAt = "2026-10-26T12:30:00.123456Z",
            segments = listOf(TranscriptSegment("segment one", 0L, 1_000L))
        ),
        processing = ReelProcessing(
            status = ProcessingStatus.COMPLETED, version = 3, groqModel = "llama-3",
            startedAt = "2026-10-25T12:00:00Z", completedAt = "2026-10-26T12:30:00.123456Z",
            ar = LanguageResult("شرح عربي", "ملخص عربي", listOf("نقطة أولى"), listOf("وسم"), "عنوان عربي"),
            en = LanguageResult("english explanation", "english summary", listOf("point one"), listOf("tag"), "english title")
        ),
        revision = 7,
        createdAt = "2026-10-25T12:00:00Z",
        updatedAt = "2026-10-26T12:30:00.123456Z",
        notes = listOf(ReelNote("00000000-0000-4000-8000-000000005001", "ملاحظة المستخدم", "2026-10-25T12:00:00Z", "2026-10-26T12:30:00Z"))
    )

    @Test fun theSnapshotWriterAndReaderAreExactInversesForRichReels() {
        val snapshot = LocalLibrarySnapshot(emptyList(), listOf(rich), emptyMap())
        val json = JSONObject(LegacyFixtures.snapshotJson(snapshot))
        // Reproduce the parser's per-record call so a failure reports its own message instead of the
        // coarse MALFORMED_RECORD code the source layer records.
        com.boz.reeliov1.data.library.ReelDto(json.getJSONArray("reels").getJSONObject(0)).toModel()
        // Surface the parser's own error text instead of the caller's coarse MALFORMED_RECORD code.
        val parsed = LegacyParser.parseData(json)
        assertTrue("parser issues: ${parsed.issues}", parsed.issues.isEmpty())
        val round = parsed.snapshot.reels.single()

        assertEquals(rich.id, round.id)
        assertEquals(rich.identity.aliases, round.identity.aliases)
        assertEquals(rich.metadata, round.metadata)
        assertEquals(rich.processing, round.processing)
        assertEquals(rich.transcript, round.transcript)
        assertEquals(rich.media, round.media)
        assertEquals(rich.notes, round.notes)
    }

    @Test fun theImporterMappingKeepsTheR2ReferenceAndAiOutput() {
        // The mapper is what the import actually inserts; a loss here is unrecoverable data loss.
        val entity = LegacyMapper.reel("user-1", rich)
        assertTrue("mediaJson lost the object key: ${entity.mediaJson}",
            entity.mediaJson.contains("u/0123456789abcdef0123456789abcdef/video/rich-one.mp4"))
        assertTrue(entity.mediaJson.contains("de274e5d4dd803e73c9c9da2d02e8c4c5d6a173a89222f4758965f5e9bbb6f95"))
        assertTrue(entity.processingJson.contains("ملخص عربي"))
        assertTrue(entity.transcriptJson.contains("full transcript body"))
    }

    @Test fun snapshotFileRoundTripsThroughTheSamePathProductionUses() = runBlocking {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        try {
            val file = LegacyFixtures.writeSnapshot(java.io.File(dir, "s.json"),
                LocalLibrarySnapshot(emptyList(), listOf(rich), emptyMap()))
            val parsed = (SnapshotFileSource(file).load() as SourceLoad.Loaded).parsed
            assertTrue("parser issues: ${parsed.issues}", parsed.issues.isEmpty())
            assertEquals(rich.processing, parsed.snapshot.reels.single().processing)
        } finally {
            dir.deleteRecursively()
        }
    }
}
