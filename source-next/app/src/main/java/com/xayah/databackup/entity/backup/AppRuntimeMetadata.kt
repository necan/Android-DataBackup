package com.xayah.databackup.entity.backup

import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class AppPermissionRecord(
    val name: String,
    val isGranted: Boolean,
    val opName: String? = null,
    val opMode: Int? = null,
)

@JsonClass(generateAdapter = true)
data class AppRuntimeMetadata(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val ssaid: String? = null,
    val permissions: List<AppPermissionRecord> = emptyList(),
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 1
        const val FILE_NAME = "metadata.json"
    }
}
