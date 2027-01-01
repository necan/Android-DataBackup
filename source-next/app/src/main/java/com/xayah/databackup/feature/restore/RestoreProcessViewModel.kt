package com.xayah.databackup.feature.restore

import androidx.lifecycle.viewModelScope
import com.xayah.databackup.App
import com.xayah.databackup.data.RestoreProcessRepository
import com.xayah.databackup.entity.BackupBackendType
import com.xayah.databackup.entity.backup.BackupSourceCategory
import com.xayah.databackup.entity.restore.PendingSsaidChange
import com.xayah.databackup.entity.restore.RestoreCategory
import com.xayah.databackup.entity.restore.RestoreItemStatus
import com.xayah.databackup.entity.restore.RestoreProcessState
import com.xayah.databackup.entity.restore.RestoreProcessStatus
import com.xayah.databackup.entity.restore.RestoreRecordResult
import com.xayah.databackup.entity.restore.RestoreRecordStatus
import com.xayah.databackup.rootservice.RemoteRootService
import com.xayah.databackup.service.RestoreService
import com.xayah.databackup.util.BaseViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal data class RestoreCurrentApp(
    val title: String,
    val currentPart: BackupSourceCategory?,
    val progress: Float,
)

internal data class RestoreProcessItemUiState(
    val category: RestoreCategory,
    val totalCount: Int,
    val completedCount: Int,
    val skippedCount: Int,
    val failedCount: Int,
    val status: RestoreItemStatus,
    val progress: Float,
    val currentApp: RestoreCurrentApp? = null,
)

internal data class RestoreProcessUiState(
    val backendType: BackupBackendType,
    val status: RestoreProcessStatus,
    val overallProgress: String,
    val items: List<RestoreProcessItemUiState>,
    val pendingSsaidChanges: List<PendingSsaidChange> = emptyList(),
    val isCommittingSsaid: Boolean = false,
    val ssaidCommitFailed: Boolean = false,
    val isExpired: Boolean = false,
) {
    val isProcessing: Boolean get() = status == RestoreProcessStatus.Pending || status == RestoreProcessStatus.Processing
    val isCanceling: Boolean get() = status == RestoreProcessStatus.Canceling
    val isFailed: Boolean get() = status == RestoreProcessStatus.Failed || status == RestoreProcessStatus.Interrupted
    val isTerminal: Boolean get() = !isProcessing && !isCanceling
    val canCancel: Boolean get() = backendType == BackupBackendType.Archive && status == RestoreProcessStatus.Processing
    val canLeave: Boolean get() = backendType == BackupBackendType.Rustic && isProcessing
    val isBackEnabled: Boolean get() = isTerminal || canCancel || canLeave
}

internal class RestoreProcessViewModel(private val mProcessRepo: RestoreProcessRepository, private val mTaskId: String) : BaseViewModel() {
    private val mState = mProcessRepo.getState(mTaskId)
    private val _isCommittingSsaid = MutableStateFlow(false)
    private val _ssaidCommitFailed = MutableStateFlow(false)

    val uiState: StateFlow<RestoreProcessUiState> = combine(
        mState,
        _isCommittingSsaid,
        _ssaidCommitFailed,
    ) { state, committing, failed ->
        state.toRestoreProcessUiState().copy(
            isCommittingSsaid = committing,
            ssaidCommitFailed = failed,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), mState.value.toRestoreProcessUiState())

    fun cancel() {
        // A dialog can outlive the displayed running state; validate against the task itself.
        val state = mState.value
        if (state.backendType == BackupBackendType.Archive && state.status == RestoreProcessStatus.Processing) {
            RestoreService.cancel(App.application, mTaskId)
        }
    }

    fun commitPendingSsaids() {
        val pending = mState.value.pendingSsaidChanges
        if (pending.isEmpty() || _isCommittingSsaid.value) {
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _isCommittingSsaid.value = true
            _ssaidCommitFailed.value = false
            val ok = runCatching { RemoteRootService.commitPendingSsaidsAndSoftReboot(changes = pending) }.getOrDefault(false)
            if (ok.not()) {
                _isCommittingSsaid.value = false
                _ssaidCommitFailed.value = true
            }
        }
    }
}

internal fun RestoreProcessState.toRestoreProcessUiState(): RestoreProcessUiState = RestoreProcessUiState(
    status = status,
    backendType = backendType,
    overallProgress = (calculateRestoreProgress(
        items.sumOf { it.completedCount.toLong() },
        items.sumOf { it.totalCount.toLong() },
    ) * 100).roundToInt().toString(),
    pendingSsaidChanges = pendingSsaidChanges,
    isExpired = isExpired,
    items = items.filter { it.totalCount > 0 }.map { item ->
        val currentApp = if (isActive && item.category == RestoreCategory.Apps && item.status == RestoreItemStatus.Processing) {
            item.records.firstOrNull { it.status == RestoreRecordStatus.Processing }?.toCurrentApp()
        } else {
            null
        }
        RestoreProcessItemUiState(
            category = item.category,
            totalCount = item.totalCount,
            completedCount = item.completedCount,
            skippedCount = item.skippedCount,
            failedCount = item.failedCount,
            status = item.status,
            progress = calculateRestoreProgress(item.completedCount.toLong(), item.totalCount.toLong()).toFloat(),
            currentApp = currentApp,
        )
    },
)

private fun RestoreRecordResult.toCurrentApp(): RestoreCurrentApp = RestoreCurrentApp(
    title = title,
    currentPart = parts.entries.firstOrNull { it.value == RestoreRecordStatus.Processing }?.key,
    progress = if (parts.isEmpty()) {
        0f
    } else {
        parts.values.count {
            it == RestoreRecordStatus.Restored || it == RestoreRecordStatus.Skipped ||
                it == RestoreRecordStatus.Failed || it == RestoreRecordStatus.Interrupted
        }.toFloat() / parts.size
    },
)

private fun calculateRestoreProgress(completedCount: Long, totalCount: Long): Double = if (totalCount > 0) {
    (completedCount.toDouble() / totalCount).coerceIn(0.0, 1.0)
} else {
    0.0
}
