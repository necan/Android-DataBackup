package com.xayah.databackup.service.restore.archive

import com.xayah.databackup.App
import com.xayah.databackup.entity.backup.BackupSourceCategory
import com.xayah.databackup.entity.restore.RestoreCategory
import com.xayah.databackup.entity.restore.RestoreEvent
import com.xayah.databackup.entity.restore.RestoreProgressCallback
import com.xayah.databackup.entity.restore.RestoreRequest
import com.xayah.databackup.entity.restore.RestoreSource
import com.xayah.databackup.entity.restore.RestoreTask
import com.xayah.databackup.entity.restore.pathsFor
import com.xayah.databackup.rootservice.RemoteRootService
import com.xayah.databackup.service.restore.RestoreHelper
import com.xayah.databackup.service.restore.toRestoreProgressCallback

internal class ArchiveRestoreHelper : RestoreHelper {
    override suspend fun restore(request: RestoreRequest, task: RestoreTask, onEvent: (RestoreEvent) -> Unit): List<String> {
        val source = checkNotNull(request.source as? RestoreSource.Archive) { "Archive restore requires an Archive source" }
        return when (task) {
            is RestoreTask.App -> {
                val app = task.source
                val parts = listOf(
                    BackupSourceCategory.Apk,
                    BackupSourceCategory.InternalData,
                    BackupSourceCategory.ExternalData,
                    BackupSourceCategory.AdditionalData,
                )
                for (part in parts) {
                    val paths = app.pathsFor(part)
                    if (paths.isEmpty()) {
                        continue
                    }
                    onEvent(RestoreEvent.AppPartStarted(task, setOf(part)))
                    RemoteRootService.restoreArchiveApp(
                        archivePath = source.path,
                        packageName = app.packageName,
                        userId = app.targetUserId,
                        sourceUserId = app.userId,
                        paths = paths,
                    )
                    onEvent(RestoreEvent.AppPartCompleted(task, setOf(part)))
                }
                val metadata = app.runtimeMetadata
                if (metadata != null) {
                    val pendingSsaid = RemoteRootService.restoreAppPermissionsAndCollectSsaid(
                        packageName = app.packageName,
                        targetUserId = app.targetUserId,
                        label = app.label,
                        metadata = metadata,
                    )
                    if (pendingSsaid != null) {
                        onEvent(RestoreEvent.AppSsaidPending(task = task, change = pendingSsaid))
                    }
                }
                emptyList()
            }
            is RestoreTask.Records -> {
                val callback = task.toRestoreProgressCallback(onEvent)
                when (task.category) {
                    RestoreCategory.Apps -> error("App restores require an App task")
                    RestoreCategory.Networks -> RemoteRootService.restoreArchiveNetworks(source.path, task.ids, callback)
                    RestoreCategory.Contacts -> RemoteRootService.restoreArchiveContacts(source.path, task.ids, callback)
                    RestoreCategory.CallLogs -> RemoteRootService.restoreArchiveCallLogs(source.path, task.ids, callback)
                    RestoreCategory.Messages -> RemoteRootService.restoreArchiveMessages(source.path, task.ids, callback)
                }
            }
        }
    }
}
