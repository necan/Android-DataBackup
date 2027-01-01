package com.xayah.databackup.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.xayah.databackup.R
import com.xayah.databackup.data.BackupConfigRepository
import com.xayah.databackup.entity.StorageVolumeInfo
import com.xayah.databackup.rootservice.RemoteRootService
import com.xayah.databackup.util.BackupPath
import com.xayah.databackup.util.KeyBackupPath
import com.xayah.databackup.util.formatToStorageSize
import com.xayah.databackup.util.readString
import com.xayah.databackup.util.saveString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

@Composable
fun BackupStorageDialog(
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val backupConfigRepo: BackupConfigRepository = koinInject()
    val scope = rememberCoroutineScope()
    var pathText by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(""))
    }
    var volumes by remember { mutableStateOf<List<StorageVolumeInfo>>(emptyList()) }
    var isScanning by remember { mutableStateOf(true) }
    val scrollState = rememberScrollState()

    fun refreshVolumes() {
        scope.launch {
            isScanning = true
            val scanned = withContext(Dispatchers.IO) {
                runCatching { RemoteRootService.listMountedStorageVolumes() }.getOrDefault(emptyList())
            }
            volumes = scanned
            isScanning = false
        }
    }

    LaunchedEffect(Unit) {
        val currentPath = withContext(Dispatchers.IO) { context.readString(BackupPath).first() }
        pathText = TextFieldValue(currentPath)
        refreshVolumes()
    }

    DataBackupDialog(
        title = stringResource(R.string.backup_storage_directory),
        onDismissRequest = onDismissRequest,
        icon = { DialogIcon(imageVector = ImageVector.vectorResource(R.drawable.ic_folder)) },
        content = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .verticalFadingEdges(scrollState),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (volumes.isNotEmpty()) {
                    PreferenceGroup {
                        volumes.forEach { volume ->
                            val title = if (volume.isExternal) {
                                "${stringResource(R.string.external_storage_otg)} (${volume.label})"
                            } else {
                                stringResource(R.string.internal_storage_label)
                            }
                            val subtitle = stringResource(
                                R.string.storage_volume_subtitle,
                                volume.fsType.uppercase(),
                                volume.availableBytes.formatToStorageSize,
                                volume.totalBytes.formatToStorageSize,
                            )
                            Preference(
                                icon = ImageVector.vectorResource(
                                    if (volume.isExternal) R.drawable.ic_database else R.drawable.ic_smartphone
                                ),
                                title = title,
                                subtitle = subtitle,
                                onClick = {
                                    pathText = TextFieldValue(volume.backupDirPath)
                                },
                            )
                        }
                    }
                }

                TextButton(
                    enabled = isScanning.not(),
                    onClick = { refreshVolumes() },
                ) {
                    Text(text = stringResource(R.string.refresh_volumes))
                }

                OutlinedTextField(
                    modifier = Modifier.fillMaxWidth(),
                    value = pathText,
                    onValueChange = { pathText = it },
                    singleLine = true,
                    shape = MaterialTheme.shapes.large,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    label = { Text(text = stringResource(R.string.custom_backup_path)) },
                    leadingIcon = {
                        Icon(
                            imageVector = ImageVector.vectorResource(R.drawable.ic_folder),
                            contentDescription = null,
                        )
                    },
                )
            }
        },
        confirmButton = {
            DialogActionButton(
                text = stringResource(R.string.save),
                enabled = pathText.text.isNotBlank(),
                icon = ImageVector.vectorResource(R.drawable.ic_check),
                onClick = {
                    val normalized = pathText.text.trim().trimEnd('/')
                    if (normalized.isNotEmpty()) {
                        scope.launch(Dispatchers.IO) {
                            context.saveString(KeyBackupPath, normalized)
                            runCatching { backupConfigRepo.loadBackupConfigsFromLocal() }
                            withContext(Dispatchers.Main) {
                                onDismissRequest()
                            }
                        }
                    }
                },
            )
        },
        dismissButton = {
            DialogDismissButton(
                text = stringResource(R.string.cancel),
                onClick = onDismissRequest,
            )
        },
    )
}
