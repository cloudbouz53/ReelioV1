package com.boz.reeliov1.data.local.importer

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class LegacyProfilePathsTest {
    private lateinit var filesDir: File
    private val relative = "library/library-snapshot.json"
    private val url = "http://127.0.0.1:8766/"
    // SHA-256 of the URL above, computed independently of the production code (shasum -a 256).
    private val oldHash = "de886c83a6a1b1364fb753b1cef396908523fc3e05578942ecf44aa2a459199a"
    private val emptyHash = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

    @Before fun setUp() { filesDir = Files.createTempDirectory("legacy-paths").toFile() }
    @After fun tearDown() { filesDir.deleteRecursively() }

    private fun write(profileId: String) =
        File(filesDir, "backends/$profileId/$relative").also { it.parentFile!!.mkdirs(); it.writeText("{}") }

    @Test fun profileIdMatchesTheHashTheRetiredBackendProfileProduced() {
        assertEquals(oldHash, LegacyProfilePaths.legacyProfileId(url))
        assertEquals(emptyHash, LegacyProfilePaths.legacyProfileId(""))
    }

    @Test fun singleProfile_matchingStoredUrl_resolvesToItsFile() {
        val expected = write(oldHash)
        assertEquals(expected, LegacyProfilePaths.resolve(filesDir, relative, url))
    }

    @Test fun singleProfile_unreadablePreference_stillFindsTheOnlyCandidate() {
        val expected = write(oldHash)
        assertEquals(expected, LegacyProfilePaths.resolve(filesDir, relative, storedUrl = ""))
    }

    @Test fun multipleProfiles_ambiguous_returnsCurrentPathWithoutGuessing() {
        write(oldHash); write("a".repeat(64))
        val resolved = LegacyProfilePaths.resolve(filesDir, relative, storedUrl = "")
        assertEquals(File(filesDir, "backends/$emptyHash/$relative"), resolved)
    }

    @Test fun multipleProfiles_currentOneExists_isPreferred() {
        val expected = write(oldHash); write("b".repeat(64))
        assertEquals(expected, LegacyProfilePaths.resolve(filesDir, relative, url))
    }

    @Test fun missingProfile_returnsCurrentPathThatDoesNotExist() {
        val resolved = LegacyProfilePaths.resolve(filesDir, relative, url)
        assertEquals(File(filesDir, "backends/$oldHash/$relative"), resolved)
        assertEquals(false, resolved.exists())
    }

    @Test fun resolvingNeverCreatesOrRewritesFiles() {
        LegacyProfilePaths.resolve(filesDir, relative, url)
        assertEquals(false, File(filesDir, "backends").exists())
    }
}
