package com.boz.reeliov1.ui.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.boz.reeliov1.R
import com.boz.reeliov1.data.library.DataResult
import com.boz.reeliov1.data.library.ReelItem
import com.boz.reeliov1.data.library.ResolvedMedia
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

private val thumbnailClient = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()

sealed interface ThumbnailLoadState {
    data object Loading : ThumbnailLoadState
    data class Success(val bitmap: Bitmap) : ThumbnailLoadState
    data object Failure : ThumbnailLoadState
    data object Empty : ThumbnailLoadState
}

@Composable
fun LibraryThumbnail(
    reel: ReelItem,
    resolve: suspend (String) -> DataResult<ResolvedMedia>
) = LibraryThumbnail(reel, resolve, fitPortrait = false)

/**
 * @param alwaysAttempt resolve even when [ReelItem.hasThumbnail] is false.
 *
 * Lists keep the flag as a cheap filter: a projection may know there is no media, and resolving every
 * card would be pointless. The details screen owns exactly one reel, and its resolver is authoritative
 * and local-first (it returns MEDIA_UNAVAILABLE without a network call when nothing exists), so it asks
 * once instead of trusting a flag that is derived from a cloud reference the device may not have written
 * yet.
 */
@Composable
fun LibraryThumbnail(
    reel: ReelItem,
    resolve: suspend (String) -> DataResult<ResolvedMedia>,
    fitPortrait: Boolean,
    alwaysAttempt: Boolean = false
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val shouldLoad = reel.hasThumbnail || alwaysAttempt
    val state by produceState<ThumbnailLoadState>(
        initialValue = if (shouldLoad) ThumbnailLoadState.Loading else ThumbnailLoadState.Empty,
        reel.id,
        shouldLoad
    ) {
        value = if (shouldLoad) ThumbnailLoadState.Loading else ThumbnailLoadState.Empty
        if (shouldLoad) {
            value = try {
                val media = resolve(reel.id) as? DataResult.Success
                val bitmap = media?.let { thumbnail(context, it.value.url) }
                if (bitmap != null) ThumbnailLoadState.Success(bitmap) else ThumbnailLoadState.Failure
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ThumbnailLoadState.Failure
            }
        }
    }

    when (val current = state) {
        ThumbnailLoadState.Loading -> ReuiSkeleton(
            modifier = Modifier
                .fillMaxSize()
                .testTag("remote_thumbnail_skeleton"),
            shape = RectangleShape
        )
        is ThumbnailLoadState.Success -> {
            val bitmap = current.bitmap.asImageBitmap()
            if (fitPortrait && current.bitmap.width < current.bitmap.height) {
                Box(Modifier.fillMaxSize()) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = null,
                        modifier = Modifier
                            .fillMaxSize()
                            .alpha(0.35f),
                        contentScale = ContentScale.Crop
                    )
                    Image(
                        bitmap = bitmap,
                        contentDescription = stringResource(R.string.video_thumbnail),
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("remote_thumbnail_image"),
                        contentScale = ContentScale.Fit
                    )
                }
            } else {
                Image(
                    bitmap = bitmap,
                    contentDescription = stringResource(R.string.video_thumbnail),
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("remote_thumbnail_image"),
                    contentScale = ContentScale.Crop
                )
            }
        }
        ThumbnailLoadState.Failure -> Box(
            Modifier
                .fillMaxSize()
                .testTag("remote_thumbnail_failure")
        )
        ThumbnailLoadState.Empty -> Box(
            Modifier
                .fillMaxSize()
                .testTag("remote_thumbnail_empty")
        )
    }
}

private suspend fun thumbnail(context: Context, url: String): Bitmap? {
    // Owner-resolved media is a content URI supplied by our FileProvider; the network client cannot
    // open it and must not be asked to.
    if (url.startsWith("content://")) {
        val bytes = withContext(Dispatchers.IO) {
            runCatching {
                context.contentResolver.openInputStream(Uri.parse(url))?.use { stream ->
                    val data = stream.readBytes()
                    data.takeIf { it.size <= 4 * 1024 * 1024 }
                }
            }.getOrNull()
        } ?: return null
        return decodeThumbnail(bytes)
    }
    val bytes = suspendCancellableCoroutine<ByteArray?> { continuation ->
        val call = thumbnailClient.newCall(Request.Builder().url(url).build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (continuation.isActive) continuation.resume(null) }
            override fun onResponse(call: Call, response: Response) {
                val data = try { response.use {
                    val source = it.body.source()
                    source.request(4L * 1024 * 1024 + 1)
                    if (!it.isSuccessful || source.buffer.size > 4L * 1024 * 1024) null else it.body.bytes()
                } } catch (_: IOException) { null }
                if (continuation.isActive) continuation.resume(data)
            }
        })
    } ?: return null
    return decodeThumbnail(bytes)
}

private suspend fun decodeThumbnail(bytes: ByteArray): Bitmap? = withContext(Dispatchers.IO) {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    if (options.outWidth <= 0 || options.outHeight <= 0) return@withContext null
    var sample = 1
    while (options.outWidth / sample > 448 || options.outHeight / sample > 336) sample *= 2
    options.inJustDecodeBounds = false; options.inSampleSize = sample
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}
