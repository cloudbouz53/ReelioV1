package com.boz.reeliov1.data.local

import android.app.Application
import com.boz.reeliov1.data.library.LibraryDetailsRepository
import com.boz.reeliov1.data.startup.AndroidCloudStartup

/**
 * Release library routing.
 *
 * The only runtime a release may use is the admitted production session installed by
 * [AndroidCloudStartup]. There is no emulator discovery and no loopback fallback: if the session is
 * absent the router reports UNAUTHORIZED and the entry gate owns the explanation.
 */
internal object LibraryModeRouting {
    private var repository: FirebaseLibraryRouter? = null

    @Synchronized
    fun create(application: Application): LibraryDetailsRepository {
        repository?.let { return it }
        val media = RoomMediaResolver(application)
        return FirebaseLibraryRouter(
            AndroidCloudStartup.runtime(),
            media::resolve
        ) { session, id ->
            media.hasMedia(session, id, com.boz.reeliov1.data.library.MediaKind.THUMBNAIL)
        }.also { repository = it }
    }

    suspend fun deactivate() {
        AndroidCloudStartup.runtime()?.deactivate()
        synchronized(this) { repository = null }
    }

    suspend fun foreground(started: Boolean) {
        AndroidCloudStartup.runtime()?.foreground(started)
    }
}