package com.boz.reeliov1.data.management

import android.app.Application
import com.boz.reeliov1.data.local.FirebaseLibraryRouter
import com.boz.reeliov1.data.local.LibraryRepositoryProvider
import com.boz.reeliov1.data.processing.ProcessingCompletionRouting
import com.boz.reeliov1.data.processing.RemoteProcessingRepository
import java.io.File
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Import entry point: private staging, free-space check, validation, merge, and staging cleanup in `finally`. */
internal object RoomBackupRestore {
    suspend fun run(application: Application, source: File): DataSummary = withContext(Dispatchers.IO) {
        val log = ImportLog.android()
        fun stop(issue: DataIssue): Nothing { log.stopped(issue.name); throw DataManagementException(issue) }
        val router = LibraryRepositoryProvider.create(application) as? FirebaseLibraryRouter ?: stop(DataIssue.AUTH)
        val handoff = ProcessingCompletionRouting.bridge(application) ?: stop(DataIssue.AUTH)
        val root = File(application.noBackupFilesDir, "room-import-staging").apply { mkdirs() }
        val work = File(root, UUID.randomUUID().toString())
        try {
            // Staged archive entries plus the per-reel copies the pipeline takes.
            if (root.usableSpace < source.length() * 3) throw DataManagementException(DataIssue.FILE)
            val extraction = File(work, "zip").also { check(it.mkdirs()) }
            val archive = RoomArchiveReader.read(source, extraction)
            val ports = RoomImportPorts(
                runtime = RoomExportCoordination::activeRuntime, router = router,
                store = ProcessingCompletionRouting.store(application), handoff = handoff,
                processing = RemoteProcessingRepository(application), workDir = File(work, "stage").also { it.mkdirs() })
            RoomBackupImporter(ports, log = log).import(archive)
        } catch (failure: DataManagementException) {
            log.stopped(failure.issue.name)
            throw failure
        } finally {
            work.deleteRecursively()
        }
    }
}
