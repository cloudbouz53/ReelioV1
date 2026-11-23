package com.boz.reeliov1.data.local.importer

import com.boz.reeliov1.data.library.Category
import com.boz.reeliov1.data.library.ContentType
import com.boz.reeliov1.data.library.LocalLibrarySnapshot
import com.boz.reeliov1.data.library.Platform
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.ReelIdentity
import com.boz.reeliov1.data.library.ReelMetadata
import com.boz.reeliov1.data.library.ReelNote
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject

/** Synthetic fixtures only. NOTE: duplicated in androidTest (same file content) because source sets are separate. */
object LegacyFixtures {
    fun uuid(n: Int) = "00000000-0000-4000-8000-%012d".format(n)
    const val T1 = "2026-10-25T12:00:00Z"
    const val T2 = "2026-10-26T12:30:00.123456Z"

    fun category(n: Int, name: String = "Cat $n") = Category(uuid(1000 + n), name, T1, T1)
    fun reel(n: Int, revision: Int = 1, notes: List<ReelNote> = emptyList(), aliases: List<String> = emptyList(),
             canonical: String = "https://example.com/c/$n", identity: String = "youtube:$n") = Reel(
        id = uuid(n),
        identity = ReelIdentity(Platform.YOUTUBE, "yt$n", identity, ContentType.VIDEO, "https://example.com/v/$n", canonical, aliases),
        metadata = ReelMetadata(title = "Title $n"), revision = revision, createdAt = T1, updatedAt = T2, notes = notes)
    fun note(n: Int, text: String = "note $n") = ReelNote(uuid(5000 + n), text, T1, T2)

    /** 3 categories, 5 reels (one with 2 notes, one with aliases), 4 memberships, 1 unfiled reel. */
    fun sample(): LocalLibrarySnapshot {
        val cats = (1..3).map { category(it) }
        val reels = listOf(reel(1, notes = listOf(note(1), note(2))), reel(2, aliases = listOf("https://example.com/alias/2")), reel(3, revision = 4), reel(4), reel(5))
        return LocalLibrarySnapshot(cats, reels, mapOf(uuid(1) to uuid(1001), uuid(2) to uuid(1001), uuid(3) to uuid(1002), uuid(4) to uuid(1003)))
    }

    fun snapshotJson(s: LocalLibrarySnapshot) = CanonicalSnapshot.toJson(s)

    fun writeSnapshot(file: File, s: LocalLibrarySnapshot): File = file.also { it.parentFile?.mkdirs(); it.writeText(snapshotJson(s)) }

    fun writeZip(file: File, s: LocalLibrarySnapshot, extraEntries: Boolean = true): File = file.also {
        ZipOutputStream(it.outputStream()).use { z ->
            if (extraEntries) { z.putNextEntry(ZipEntry("media/video.mp4")); z.write(ByteArray(64) { 1 }); z.closeEntry() }
            val manifest = JSONObject().put("format", "reelio-backup").put("version", 1).put("data", JSONObject(snapshotJson(s)))
            z.putNextEntry(ZipEntry("manifest.json")); z.write(manifest.toString().toByteArray()); z.closeEntry()
        }
    }
}
