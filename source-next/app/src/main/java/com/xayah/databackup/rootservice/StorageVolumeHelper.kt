package com.xayah.databackup.rootservice

import android.os.StatFs
import com.xayah.databackup.entity.StorageVolumeInfo
import com.xayah.databackup.util.LogHelper
import com.xayah.databackup.util.PathHelper
import java.io.File

internal object StorageVolumeHelper {
    private const val TAG = "StorageVolumeHelper"
    private const val PROC_MOUNTS = "/proc/mounts"
    private const val MEDIA_RW_PREFIX = "/mnt/media_rw/"
    private const val BACKUP_FOLDER_NAME = "DataBackup"

    private val SUPPORTED_EXTERNAL_FS: Set<String> = setOf(
        "vfat",
        "exfat",
        "sdfat",
        "ntfs",
        "ntfs3",
        "fuseblk",
        "ext4",
        "f2fs",
    )

    internal data class ParsedMount(
        val mountPoint: String,
        val fsType: String,
        val label: String,
    )

    fun parseExternalMounts(mountsContent: String): List<ParsedMount> {
        val seen = mutableSetOf<String>()
        val result = mutableListOf<ParsedMount>()
        mountsContent.lineSequence().forEach { rawLine ->
            val parts = rawLine.trim().split(' ')
            if (parts.size < 3) {
                return@forEach
            }
            val mountPoint = decodeMountEscapes(parts[1])
            val fsType = parts[2].lowercase()
            if (mountPoint.startsWith(MEDIA_RW_PREFIX).not()) {
                return@forEach
            }
            val remainder = mountPoint.removePrefix(MEDIA_RW_PREFIX)
            if (remainder.isBlank() || remainder.contains('/')) {
                return@forEach
            }
            if (fsType !in SUPPORTED_EXTERNAL_FS) {
                return@forEach
            }
            if (seen.add(mountPoint)) {
                result.add(ParsedMount(mountPoint = mountPoint, fsType = fsType, label = remainder))
            }
        }
        return result
    }

    fun listMountedVolumes(): List<StorageVolumeInfo> {
        val volumes = mutableListOf<StorageVolumeInfo>()
        val internalRoot = "${PathHelper.EMULATED_STORAGE_ROOT}/0"
        val (internalAvail, internalTotal) = readStatBytes(path = internalRoot)
        volumes.add(
            StorageVolumeInfo(
                path = internalRoot,
                backupDirPath = PathHelper.DEFAULT_BACKUP_PATH,
                label = "Internal Storage",
                fsType = "emulated",
                availableBytes = internalAvail,
                totalBytes = internalTotal,
                isExternal = false,
            )
        )

        val mountsFile = File(PROC_MOUNTS)
        if (mountsFile.isFile && mountsFile.canRead()) {
            runCatching {
                val parsed = parseExternalMounts(mountsContent = mountsFile.readText(Charsets.UTF_8))
                for (mount in parsed) {
                    val dir = File(mount.mountPoint)
                    if (dir.isDirectory.not()) {
                        continue
                    }
                    val (avail, total) = readStatBytes(path = mount.mountPoint)
                    volumes.add(
                        StorageVolumeInfo(
                            path = mount.mountPoint,
                            backupDirPath = "${mount.mountPoint}/$BACKUP_FOLDER_NAME",
                            label = mount.label,
                            fsType = mount.fsType,
                            availableBytes = avail,
                            totalBytes = total,
                            isExternal = true,
                        )
                    )
                }
            }.onFailure { error ->
                LogHelper.w(TAG, "listMountedVolumes", "Failed to scan external mounts: ${error.javaClass.simpleName}")
            }
        }
        return volumes
    }

    private fun readStatBytes(path: String): Pair<Long, Long> = runCatching {
        val stat = StatFs(path)
        stat.availableBytes to stat.totalBytes
    }.getOrDefault(0L to 0L)

    private fun decodeMountEscapes(raw: String): String = raw
        .replace("\\040", " ")
        .replace("\\011", "\t")
        .replace("\\012", "\n")
        .replace("\\134", "\\")
}
