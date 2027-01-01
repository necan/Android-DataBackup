package com.xayah.databackup.entity

import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class StorageVolumeInfo(
    val path: String,
    val backupDirPath: String,
    val label: String,
    val fsType: String,
    val availableBytes: Long,
    val totalBytes: Long,
    val isExternal: Boolean,
)
