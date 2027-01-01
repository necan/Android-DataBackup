package com.xayah.databackup.rootservice

import android.app.AppOpsManager
import android.app.AppOpsManagerHidden
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PackageManagerHidden
import android.content.pm.PermissionInfo
import android.os.UserHandleHidden
import com.xayah.databackup.entity.backup.AppPermissionRecord
import com.xayah.databackup.util.LogHelper
import com.xayah.hiddenapi.castTo

internal data class PermissionRestoreSummary(
    val restoredCount: Int,
    val skippedCount: Int,
    val failedCount: Int,
)

internal class PermissionHelper(
    private val mPackageManager: PackageManager,
    private val mPackageManagerHidden: PackageManagerHidden,
    private val mAppOpsManagerHidden: AppOpsManagerHidden,
) {
    companion object {
        private const val TAG = "PermissionHelper"

        val SPECIAL_APPOP_PERMISSIONS: Set<String> = setOf(
            "android.permission.SYSTEM_ALERT_WINDOW",
            "android.permission.WRITE_SETTINGS",
            "android.permission.REQUEST_INSTALL_PACKAGES",
            "android.permission.PACKAGE_USAGE_STATS",
            "android.permission.ACCESS_NOTIFICATION_POLICY",
        )

        fun isDangerousPermission(protectionLevel: Int): Boolean =
            (protectionLevel and PermissionInfo.PROTECTION_MASK_BASE) == PermissionInfo.PROTECTION_DANGEROUS
    }

    fun collectPermissions(packageName: String, userId: Int): List<AppPermissionRecord> {
        val packageInfo = runCatching {
            mPackageManagerHidden.getPackageInfoAsUser(packageName, PackageManager.GET_PERMISSIONS, userId)
        }.getOrNull() ?: return emptyList()
        val uid = packageInfo.applicationInfo?.uid ?: return emptyList()
        val requested = packageInfo.requestedPermissions ?: return emptyList()
        val flags = packageInfo.requestedPermissionsFlags ?: IntArray(requested.size)

        val records = mutableListOf<AppPermissionRecord>()
        for (i in requested.indices) {
            val permName = requested[i] ?: continue
            val isGranted = i < flags.size && (flags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0

            val isDangerous = runCatching {
                val permInfo = mPackageManager.getPermissionInfo(permName, 0)
                isDangerousPermission(protectionLevel = permInfo.protectionLevel)
            }.getOrDefault(false)

            val isSpecialOp = permName in SPECIAL_APPOP_PERMISSIONS
            if (isDangerous.not() && isSpecialOp.not()) {
                continue
            }

            var opName: String? = null
            var opMode: Int? = null
            if (isSpecialOp) {
                runCatching {
                    val opCode = AppOpsManagerHidden.permissionToOpCode(permName)
                    if (opCode != AppOpsManagerHidden.OP_NONE) {
                        val publicName = AppOpsManagerHidden.opToPublicName(opCode)
                        if (publicName.isNullOrBlank().not()) {
                            val mode = mAppOpsManagerHidden.checkOpNoThrow(opCode, uid, packageName)
                            if (mode != AppOpsManager.MODE_ERRORED) {
                                opName = publicName
                                opMode = mode
                            }
                        }
                    }
                }
            }

            records.add(
                AppPermissionRecord(
                    name = permName,
                    isGranted = isGranted,
                    opName = opName,
                    opMode = opMode,
                )
            )
        }
        return records
    }

    fun restorePermissions(packageName: String, userId: Int, records: List<AppPermissionRecord>): PermissionRestoreSummary {
        if (records.isEmpty()) {
            return PermissionRestoreSummary(restoredCount = 0, skippedCount = 0, failedCount = 0)
        }
        val packageInfo = runCatching {
            mPackageManagerHidden.getPackageInfoAsUser(packageName, PackageManager.GET_PERMISSIONS, userId)
        }.getOrNull() ?: return PermissionRestoreSummary(restoredCount = 0, skippedCount = records.size, failedCount = 0)
        val uid = packageInfo.applicationInfo?.uid ?: return PermissionRestoreSummary(restoredCount = 0, skippedCount = records.size, failedCount = 0)
        val requestedSet = packageInfo.requestedPermissions?.filterNotNull()?.toSet().orEmpty()
        val userHandle = UserHandleHidden.of(userId)

        var restored = 0
        var skipped = 0
        var failed = 0

        for (record in records) {
            if (record.name !in requestedSet) {
                skipped += 1
                continue
            }

            val isDangerousOnTarget = runCatching {
                val permInfo = mPackageManager.getPermissionInfo(record.name, 0)
                isDangerousPermission(protectionLevel = permInfo.protectionLevel)
            }.getOrDefault(false)

            var handled = false
            var hasFailure = false

            if (isDangerousOnTarget) {
                handled = true
                runCatching {
                    val clearMask = PackageManagerHidden.FLAG_PERMISSION_USER_SET or PackageManagerHidden.FLAG_PERMISSION_USER_FIXED
                    mPackageManagerHidden.updatePermissionFlags(record.name, packageName, clearMask, 0, userHandle)
                    if (record.isGranted) {
                        mPackageManagerHidden.grantRuntimePermission(packageName, record.name, userHandle)
                    } else {
                        mPackageManagerHidden.revokeRuntimePermission(packageName, record.name, userHandle)
                    }
                    mPackageManagerHidden.updatePermissionFlags(
                        record.name,
                        packageName,
                        PackageManagerHidden.FLAG_PERMISSION_USER_SET,
                        PackageManagerHidden.FLAG_PERMISSION_USER_SET,
                        userHandle,
                    )
                }.onFailure { error ->
                    hasFailure = true
                    LogHelper.w(TAG, "restorePermissions", "Runtime perm failed: ${record.name}, ${error.javaClass.simpleName}: ${error.message}")
                }
            }

            val targetOpName = record.opName
            val targetOpMode = record.opMode
            if (targetOpName != null && targetOpMode != null && targetOpMode != AppOpsManager.MODE_ERRORED) {
                val opCode = runCatching { AppOpsManagerHidden.strOpToOp(targetOpName) }.getOrDefault(AppOpsManagerHidden.OP_NONE)
                if (opCode != AppOpsManagerHidden.OP_NONE) {
                    handled = true
                    runCatching {
                        mAppOpsManagerHidden.setMode(opCode, uid, packageName, targetOpMode)
                    }.onFailure { error ->
                        hasFailure = true
                        LogHelper.w(TAG, "restorePermissions", "AppOp failed: $targetOpName, ${error.javaClass.simpleName}: ${error.message}")
                    }
                }
            }

            when {
                handled.not() -> skipped += 1
                hasFailure -> failed += 1
                else -> restored += 1
            }
        }

        LogHelper.i(TAG, "restorePermissions", "pkg=$packageName user=$userId restored=$restored skipped=$skipped failed=$failed")
        return PermissionRestoreSummary(restoredCount = restored, skippedCount = skipped, failedCount = failed)
    }
}
