package com.xayah.databackup.data

import android.os.Process
import android.os.UserHandleHidden
import com.squareup.moshi.Moshi
import com.squareup.moshi.adapter
import com.xayah.databackup.database.entity.App
import com.xayah.databackup.database.entity.Info
import com.xayah.databackup.database.entity.Option
import com.xayah.databackup.database.entity.Storage
import com.xayah.databackup.entity.BackupConfig
import com.xayah.databackup.entity.backup.AppRuntimeMetadata
import com.xayah.databackup.entity.backup.BackupSourcePath
import com.xayah.databackup.entity.restore.RestoreSource
import com.xayah.databackup.entity.restore.RestoreSourceInfo
import com.xayah.databackup.entity.restore.RestoreState
import com.xayah.databackup.rootservice.RemoteRootService
import com.xayah.databackup.service.archive.ArchiveRecordPaths
import com.xayah.databackup.service.restore.RestoreMetadataHelper
import com.xayah.databackup.service.restore.RestoreRecordId
import com.xayah.databackup.service.restore.archive.ArchiveRestorePaths
import com.xayah.databackup.util.PathHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class ArchiveRepository {
    suspend fun loadRestoreState(config: BackupConfig): RestoreState = withContext(Dispatchers.IO) {
        require(config.path.isNotBlank()) { "Archive path is empty" }
        check(RemoteRootService.exists(config.path)) { "Archive is unavailable" }
        val recordUserId = UserHandleHidden.getUserId(Process.myUid())
        val files = buildMap {
            for ((metadataPath, relative) in ArchiveRecordPaths.getRelativePaths(recordUserId)) {
                val path = "${config.path}/$relative"
                if (RemoteRootService.exists(path)) {
                    put(metadataPath, RemoteRootService.readText(path))
                }
            }
        }
        val apps = mutableMapOf<String, App>()
        val sources = mutableMapOf<String, List<BackupSourcePath>>()
        val metadataMap = mutableMapOf<String, AppRuntimeMetadata>()
        val metadataAdapter = Moshi.Builder().build().adapter<AppRuntimeMetadata>()
        for (directory in RemoteRootService.listFilePaths(path = PathHelper.getBackupAppsDir(config.path), listFiles = false, listDirs = true)) {
            val source = ArchiveRestorePaths.parseAppDirectory(PathHelper.getChildPath(directory.path)) ?: continue
            val packageName = source.packageName
            val userId = source.userId
            val paths = ArchiveRestorePaths.getAppArchivePaths(config.path, packageName, source.userId).filterKeys { RemoteRootService.exists(it) }
            if (paths.isEmpty()) {
                continue
            }
            val id = RestoreRecordId.getAppId(userId, packageName)
            apps[id] = App(
                packageName = packageName,
                userId = userId,
                info = Info(label = packageName),
                option = Option(
                    apk = false,
                    internalData = false,
                    externalData = false,
                    additionalData = false
                ),
                storage = Storage()
            )
            sources[id] = paths.map { (path, category) -> BackupSourcePath(path, category) }
            val metadataPath = PathHelper.getBackupAppsMetadataFilePath(parent = config.path, packageName = packageName, userId = userId)
            if (RemoteRootService.exists(metadataPath)) {
                runCatching { metadataAdapter.fromJson(RemoteRootService.readText(metadataPath)) }.getOrNull()?.let { metadata ->
                    metadataMap[id] = metadata
                }
            }
        }
        val inventory = RestoreMetadataHelper().deserializeInventory(files).copy(
            usersMap = apps.values.map { it.userId }.distinct().associateWith { it.toString() },
            apps = apps,
            appSources = sources,
            availableAppParts = sources.mapValues { (_, paths) -> paths.map { it.category }.toSet() },
            appRuntimeMetadata = metadataMap,
        )
        RestoreState(
            loading = false,
            config = config,
            source = RestoreSource.Archive(config.path),
            sourceInfo = RestoreSourceInfo(config.uuidString, config.updatedAt, null),
            inventory = inventory,
            selected = inventory.allIds,
            appParts = inventory.availableAppParts,
        )
    }
}
