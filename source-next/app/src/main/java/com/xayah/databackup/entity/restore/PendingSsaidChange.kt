package com.xayah.databackup.entity.restore

import com.squareup.moshi.JsonClass

@JsonClass(generateAdapter = true)
data class PendingSsaidChange(
    val userId: Int,
    val packageName: String,
    val uid: Int,
    val ssaid: String,
    val label: String = "",
)
