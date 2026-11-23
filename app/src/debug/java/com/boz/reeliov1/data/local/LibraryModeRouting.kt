package com.boz.reeliov1.data.local

import android.app.Application
import com.boz.reeliov1.data.library.LibraryDetailsRepository
import com.boz.reeliov1.data.startup.AndroidCloudStartup
import com.boz.reeliov1.data.sync.EmulatorEndpoints
import com.boz.reeliov1.data.sync.EmulatorSyncRuntime
import com.boz.reeliov1.data.sync.SyncRuntime
import kotlinx.coroutines.*

/**
 * Source-set boundary: only explicit debug ROOM selection reaches Firebase construction.
 *
 * Two runtimes can serve ROOM and they are mutually exclusive. The real cloud runtime wins whenever
 * `AndroidCloudStartup` installed it — which only happens for a build that is debuggable, explicitly
 * isolated, bound to a complete Firebase project and running with ROOM — and the Firestore-emulator
 * runtime is the fallback the instrumented suites use. Resolving cloud *first* is the fix for the
 * staging defect: previously every debug ROOM build was routed to `10.0.2.2:8080`, so an isolated
 * staging APK could authenticate against the real project and still read from a loopback emulator.
 */
internal object LibraryModeRouting {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var repository: FirebaseLibraryRouter? = null
    private var startup: Job? = null
    @Volatile private var foreground = false

    /**
     * Cloud when it actually holds an admitted session, otherwise the emulator runtime.
     *
     * "Cloud first" is the rule that stopped an isolated staging APK authenticating against the real
     * project while reading a loopback emulator, and it is preserved: an admitted cloud runtime always
     * wins. What it must not do is prefer a cloud runtime that exists but has not signed anybody in —
     * `AndroidCloudStartup.runtime()` is installed by the start-up gate whether or not a session was ever
     * admitted, so under the blind ordering every library write in a process that also has a perfectly
     * good fenced emulator session failed with UNAUTHORIZED. The two runtimes never share a session, so
     * choosing the one that has one cannot cross owners.
     */
    private fun active(): SyncRuntime? {
        val production = AndroidCloudStartup.runtime()
        val emulator = EmulatorSyncRuntime.current()
        return listOf(production, emulator)
            .filterNotNull()
            .firstOrNull { it.session.value != null }
            ?: production
            ?: emulator
    }

    /** The runtime this repository is bound to: cloud when admitted, otherwise the emulator fallback. */
    private fun resolve(): SyncRuntime? = active()

    /**
     * T12: the same selected runtime the library uses. The recovery provider must never choose a
     * database or start an emulator session of its own; it reads exactly this selection.
     */
    internal fun selectedRuntime(): SyncRuntime? = resolve()

    @Synchronized fun create(application: Application): LibraryDetailsRepository {
        repository?.let { return it }
        // Cloud first when it is admitted. An isolated staging install must never be served by the
        // loopback emulator, and that is enforced by the session rule in [active] rather than by presence.
        val cloud = AndroidCloudStartup.runtime()?.takeIf { it.session.value != null }
        val existing = if (cloud != null) null else EmulatorSyncRuntime.current() // lookup only, no SDK or disk
        val media = RoomMediaResolver(application)
        val routed = FirebaseLibraryRouter(cloud ?: existing, media::resolve) { session, id ->
            media.hasMedia(session, id, com.boz.reeliov1.data.library.MediaKind.THUMBNAIL)
        }
        repository = routed
        if (cloud == null && existing?.session?.value == null) startup = scope.launch {
            try {
                // SDK initialization, preferences and Room opening are all off Main.
                // An explicit debug ROOM build is the opt-in; production is never discovered.
                val settings = application.getSharedPreferences("stage5-emulators", Application.MODE_PRIVATE)
                val runtime = existing ?: EmulatorSyncRuntime.configure(application,
                    EmulatorEndpoints(settings.getString("host", null) ?: "10.0.2.2"))
                routed.bind(runtime)
                runtime.foreground(foreground)
                runtime.start()
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* runtime.status retains recovery; repository remains blocked */ }
        }
        return routed
    }

    suspend fun deactivate() = withContext(NonCancellable + Dispatchers.IO) {
        val job = synchronized(this@LibraryModeRouting) { startup.also { startup = null } }
        job?.cancelAndJoin()
        active()?.deactivate()
        synchronized(this@LibraryModeRouting) { repository = null }
    }

    suspend fun foreground(started: Boolean) {
        foreground = started
        active()?.foreground(started)
    }
}
