package com.boz.reeliov1.data.local

import android.app.Application
import com.boz.reeliov1.data.library.LibraryDetailsRepository

/** The single place where the Library repository is created: Room is the only storage authority. */
object LibraryRepositoryProvider {
    fun create(application: Application): LibraryDetailsRepository = LibraryModeRouting.create(application)

    /** Explicit debug deactivation fences sessions and cancels work, never deletes account data. */
    suspend fun deactivateRoom() = LibraryModeRouting.deactivate()

    suspend fun foreground(started: Boolean) = LibraryModeRouting.foreground(started)
}
