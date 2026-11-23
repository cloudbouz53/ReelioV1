package com.boz.reeliov1

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.boz.reeliov1.data.AppLanguage
import com.boz.reeliov1.data.ThemeMode
import com.boz.reeliov1.data.library.ContentType
import com.boz.reeliov1.data.library.DataFailure
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.MediaReference
import com.boz.reeliov1.data.library.MediaState
import com.boz.reeliov1.data.library.Platform
import com.boz.reeliov1.data.library.Reel
import com.boz.reeliov1.data.library.ReelIdentity
import com.boz.reeliov1.data.library.ReelItem
import com.boz.reeliov1.data.library.ReelMedia
import com.boz.reeliov1.data.library.ReelMetadata
import com.boz.reeliov1.data.library.ResolvedMedia
import com.boz.reeliov1.ui.components.LibraryReelResultCard
import com.boz.reeliov1.ui.components.LibraryThumbnail
import com.boz.reeliov1.ui.components.VIDEO_DETAILS_HERO_ASPECT_RATIO
import com.boz.reeliov1.ui.components.VideoDetailsMediaHero
import com.boz.reeliov1.ui.theme.ReelioTheme
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ThumbnailMediaInstrumentationTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun remoteThumbnail_waitingShowsSkeletonWithinThumbnailBounds() {
        val pending = CompletableDeferred<DataResult<ResolvedMedia>>()
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                Box(Modifier.size(width = 112.dp, height = 84.dp)) {
                    LibraryThumbnail(reelItem(hasThumbnail = true)) { pending.await() }
                }
            }
        }

        val container = compose.onNodeWithTag("remote_thumbnail_skeleton").assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        assertEquals(112f, (container.right - container.left).value, 0.5f)
        assertEquals(84f, (container.bottom - container.top).value, 0.5f)
        compose.onNodeWithTag("remote_thumbnail_image").assertDoesNotExist()
        compose.onNodeWithTag("remote_thumbnail_failure").assertDoesNotExist()
    }

    @Test
    fun remoteThumbnail_successReplacesSkeletonWithoutChangingBounds() {
        val server = MockWebServer()
        server.enqueue(MockResponse.Builder().code(200).body(Buffer().write(png(40, 80))).build())
        server.start()
        // The resolution is held open until the skeleton has been measured. In a warm process (one that
        // has already exercised OkHttp) the loopback fetch can finish before the first semantics read,
        // which would make this test depend on how quickly the client completes rather than on the
        // loading -> loaded state machine it is asserting. Observed as an order-dependent failure in the
        // 91-test root sweep with `Expected exactly '1' node but could not find any node that satisfies:
        // (TestTag = 'remote_thumbnail_skeleton')`; the sibling `remoteThumbnail_waiting…` test, which
        // never completes its resolution, passed in the same process.
        val release = CompletableDeferred<Unit>()
        try {
            compose.setContent {
                ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                    Box(Modifier.size(width = 112.dp, height = 84.dp)) {
                        LibraryThumbnail(
                            reel = reelItem(hasThumbnail = true),
                            resolve = {
                                release.await()
                                DataResult.Success(resolvedMedia(server.url("/portrait.png").toString()))
                            },
                            fitPortrait = true
                        )
                    }
                }
            }
            val skeleton = compose.onNodeWithTag("remote_thumbnail_skeleton").getUnclippedBoundsInRoot()
            release.complete(Unit)
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithTag("remote_thumbnail_image").fetchSemanticsNodes().isNotEmpty()
            }
            val image = compose.onNodeWithTag("remote_thumbnail_image").assertIsDisplayed()
                .getUnclippedBoundsInRoot()
            assertEquals(skeleton, image)
            compose.onNodeWithTag("remote_thumbnail_skeleton").assertDoesNotExist()
            compose.onNodeWithTag("remote_thumbnail_failure").assertDoesNotExist()
        } finally {
            // Never leave the composition's only suspension point unresolved when an assertion throws.
            release.complete(Unit)
            server.close()
        }
    }

    @Test
    fun remoteThumbnail_confirmedFailureRestoresExistingFallback() {
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                Box(Modifier.size(width = 112.dp, height = 84.dp)) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(Color.LightGray)
                            .testTag("existing_thumbnail_fallback")
                    )
                    LibraryThumbnail(reelItem(hasThumbnail = true)) {
                        DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE)
                    }
                }
            }
        }

        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag("remote_thumbnail_failure").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("existing_thumbnail_fallback").assertIsDisplayed()
        compose.onNodeWithTag("remote_thumbnail_skeleton").assertDoesNotExist()
        compose.onNodeWithTag("remote_thumbnail_image").assertDoesNotExist()
    }

    @Test
    fun videoDetailsHero_loadsAThumbnailEvenWhenTheReelCarriesNoMediaReference() {
        // The exact production shape for a reel whose thumbnail came from the owner-resolved local
        // file provider: `media` is empty, so `hasThumbnail` is false, yet the resolver can serve it.
        // The details hero must ask the resolver instead of trusting the flag.
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(context.cacheDir, "resolved-media/always-attempt.png").apply {
            parentFile?.mkdirs()
            writeBytes(png(40, 80))
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.media", file)
        val reel = reel("00000000-0000-4000-8000-000000000013", Platform.FACEBOOK)
            .copy(media = ReelMedia())
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                VideoDetailsMediaHero(
                    reel = reel,
                    isResolvingVideo = false,
                    resolveThumbnail = {
                        DataResult.Success(
                            ResolvedMedia(uri.toString(), persistent = false, expiresAt = null,
                                objectKey = null, mimeType = "image/png")
                        )
                    },
                    onPlayClick = {},
                    modifier = Modifier.width(320.dp)
                )
            }
        }

        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithTag("remote_thumbnail_image").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("remote_thumbnail_failure").assertDoesNotExist()
    }

    @Test
    fun videoDetailsHero_portraitAndLandscapeKeepCanonicalGeometry() {
        val portrait = reel("00000000-0000-4000-8000-000000000011", Platform.FACEBOOK)
        val landscape = reel("00000000-0000-4000-8000-000000000012", Platform.YOUTUBE)
        val server = MockWebServer()
        server.enqueue(MockResponse.Builder().code(200).body(Buffer().write(png(40, 80))).build())
        server.enqueue(MockResponse.Builder().code(200).body(Buffer().write(png(80, 40))).build())
        server.start()
        var current by mutableStateOf(portrait)
        try {
            compose.setContent {
                ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                    VideoDetailsMediaHero(
                        reel = current,
                        isResolvingVideo = false,
                        resolveThumbnail = { id ->
                            DataResult.Success(resolvedMedia(server.url("/$id.png").toString()))
                        },
                        onPlayClick = {},
                        modifier = Modifier.width(320.dp)
                    )
                }
            }

            val heroBeforeLoad = compose.onNodeWithTag("video_details_media_hero")
                .getUnclippedBoundsInRoot()
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithTag("remote_thumbnail_image").fetchSemanticsNodes().isNotEmpty()
            }
            val portraitHero = compose.onNodeWithTag("video_details_media_hero").getUnclippedBoundsInRoot()
            assertEquals(heroBeforeLoad, portraitHero)
            assertEquals(
                VIDEO_DETAILS_HERO_ASPECT_RATIO,
                (portraitHero.right - portraitHero.left).value /
                    (portraitHero.bottom - portraitHero.top).value,
                0.02f
            )

            compose.runOnIdle { current = landscape }
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithTag("remote_thumbnail_image").fetchSemanticsNodes().isNotEmpty()
            }
            val landscapeHero = compose.onNodeWithTag("video_details_media_hero").getUnclippedBoundsInRoot()
            assertEquals(portraitHero, landscapeHero)
        } finally {
            server.close()
        }
    }

    @Test
    fun sharedReelResultCard_preservesMetadataAndNavigation() {
        var openedId: String? = null
        val item = reelItem(hasThumbnail = false).copy(
            title = "Saved Reel",
            creator = "Creator",
            platform = "Facebook",
            categoryName = "Education",
            durationMs = 72_000
        )
        compose.setContent {
            ReelioTheme(themeMode = ThemeMode.LIGHT, language = AppLanguage.ENGLISH) {
                LibraryReelResultCard(
                    reel = item,
                    onClick = { openedId = item.id },
                    resolveThumbnail = { DataResult.Failure(DataFailure.MEDIA_UNAVAILABLE) },
                    modifier = Modifier.testTag("shared_result_card")
                )
            }
        }

        compose.onNodeWithText("Saved Reel").assertIsDisplayed()
        compose.onNodeWithText("Creator · Facebook").assertIsDisplayed()
        compose.onNodeWithText("Education · 01:12").assertIsDisplayed()
        compose.onNodeWithTag("shared_result_card").performClick()
        compose.runOnIdle { assertEquals(item.id, openedId) }
    }

    private fun reelItem(hasThumbnail: Boolean) = ReelItem(
        id = "00000000-0000-4000-8000-000000000003",
        title = "Title",
        creator = "Creator",
        platform = "YouTube",
        durationMs = 12_000,
        createdAt = "2026-10-26T00:00:00Z",
        categoryId = null,
        hasThumbnail = hasThumbnail
    )

    private fun reel(id: String, platform: Platform) = Reel(
        id = id,
        identity = ReelIdentity(
            platform = platform,
            platformContentId = id,
            canonicalIdentity = "${platform.name}:$id",
            contentType = ContentType.VIDEO,
            originalUrl = "https://example.com/$id",
            canonicalUrl = "https://example.com/$id"
        ),
        metadata = ReelMetadata(title = "Title", creator = "Creator", durationMs = 72_000),
        media = ReelMedia(
            thumbnail = MediaReference(
                state = MediaState.SOURCE,
                sourceUrl = "https://example.com/$id.png"
            )
        )
    )

    private fun resolvedMedia(url: String) = ResolvedMedia(
        url = url,
        persistent = true,
        expiresAt = "2026-10-29T00:00:00Z",
        objectKey = "reelio/thumbnails/test.png",
        mimeType = "image/png"
    )

    private fun png(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.BLUE)
        return ByteArrayOutputStream().use { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
            output.toByteArray()
        }
    }
}
