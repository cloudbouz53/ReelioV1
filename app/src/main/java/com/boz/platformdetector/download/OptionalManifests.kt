package com.boz.platformdetector.download

import java.io.IOException
import kotlinx.coroutines.CancellationException

/** Optional discovery must not discard already usable media or swallow caller cancellation. */
class OptionalManifests {
    var error: DownloadFailure? = null
        private set

    suspend fun expand(block: suspend () -> List<TrackSource>): List<TrackSource> = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        error = when (failure) {
            is DownloadFailure -> failure
            is IOException -> DownloadFailure("NETWORK_FAILED")
            else -> DownloadFailure("DOWNLOAD_FAILED")
        }
        emptyList()
    }
}
