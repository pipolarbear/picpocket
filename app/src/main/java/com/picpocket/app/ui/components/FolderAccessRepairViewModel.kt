package com.picpocket.app.ui.components

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.picpocket.app.data.repository.WorkflowRepository
import com.picpocket.app.data.workflow.FolderAccessRepairBus
import com.picpocket.app.data.workflow.WorkflowRunNotifier
import com.picpocket.app.domain.workflow.FolderAccessRepair
import com.picpocket.app.domain.workflow.RetryOutcome
import com.picpocket.app.domain.workflow.model.FolderAccessFix
import com.picpocket.app.domain.workflow.model.Workflow
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** A picked folder that is not the workflow's stored folder and needs confirmation. */
data class PendingFolder(val uri: String, val name: String)

data class FolderAccessRepairUiState(
    val request: FolderAccessFix? = null,
    /** Incremented to ask the host to open the system folder picker exactly once. */
    val pickRequest: Long = 0,
    val initialFolderUri: String? = null,
    val pendingDifferent: PendingFolder? = null,
    /** The last picked folder could not be persisted; offer another try. */
    val grantFailed: Boolean = false,
    val message: String? = null,
    val openWorkflows: Boolean = false,
)

/**
 * Drives the folder re-grant flow: opens the picker pre-navigated to the saved
 * folder, stores the new grant on the save step, and retries the blocked run.
 */
@HiltViewModel
class FolderAccessRepairViewModel @Inject constructor(
    private val repository: WorkflowRepository,
    private val repair: FolderAccessRepair,
    private val bus: FolderAccessRepairBus,
    private val notifier: WorkflowRunNotifier,
    private val savedStateHandle: SavedStateHandle,
) : ViewModel() {

    private val _uiState = MutableStateFlow(FolderAccessRepairUiState())
    val uiState: StateFlow<FolderAccessRepairUiState> = _uiState.asStateFlow()

    /** Monotonic so a second request cannot reuse the previous launch token. */
    private var pickCounter = 0L

    init {
        viewModelScope.launch { bus.requests.collect { handleRequest(it) } }
    }

    /** Called by the host immediately before it launches the system picker. */
    fun onPickerLaunching() {
        val fix = _uiState.value.request ?: return
        savedStateHandle[KEY_LAUNCHED] = requestKey(fix)
    }

    fun onFolderPicked(picked: Uri?) {
        val fix = _uiState.value.request ?: return
        if (picked == null) {
            finish(openWorkflows = true)
            return
        }
        viewModelScope.launch {
            val workflow = repository.get(fix.workflowId)
            if (workflow == null) {
                finish("This workflow no longer exists", openWorkflows = true)
                return@launch
            }
            if (!repair.takeGrant(picked)) {
                _uiState.update { it.copy(grantFailed = true) }
                return@launch
            }
            if (!repair.isSameFolder(fix.folderUri, picked)) {
                _uiState.update {
                    it.copy(
                        pendingDifferent = PendingFolder(
                            uri = picked.toString(),
                            name = repair.displayName(picked),
                        ),
                    )
                }
                return@launch
            }
            applyAndRetry(workflow, fix, picked)
        }
    }

    fun confirmDifferentFolder() {
        val pending = _uiState.value.pendingDifferent ?: return
        val fix = _uiState.value.request ?: return
        viewModelScope.launch {
            val workflow = repository.get(fix.workflowId)
            if (workflow == null) {
                finish("This workflow no longer exists", openWorkflows = true)
                return@launch
            }
            applyAndRetry(workflow, fix, Uri.parse(pending.uri))
        }
    }

    fun cancelDifferentFolder() {
        _uiState.update { it.copy(pendingDifferent = null) }
        finish(openWorkflows = true)
    }

    fun retryPick() {
        val fix = _uiState.value.request ?: return
        val token = ++pickCounter
        _uiState.update {
            it.copy(
                grantFailed = false,
                initialFolderUri = fix.folderUri,
                pickRequest = token,
            )
        }
    }

    fun cancelGrantFailed() = finish(openWorkflows = true)

    fun consumeMessage() {
        _uiState.update { it.copy(message = null) }
    }

    fun onWorkflowsOpened() {
        _uiState.update { it.copy(openWorkflows = false) }
    }

    private suspend fun handleRequest(fix: FolderAccessFix?) {
        if (fix == null) return
        if (repair.hasAccess(fix.folderUri)) {
            // The notification (or warning) outlived the problem: just retry.
            _uiState.value = FolderAccessRepairUiState(request = fix)
            val workflow = repository.get(fix.workflowId)
            val message = if (workflow == null) {
                "This workflow no longer exists"
            } else {
                retryMessage(repair.retryBlockedRun(workflow, fix))
            }
            notifier.clearFailed()
            finish(message, openWorkflows = workflow == null)
            return
        }
        val key = requestKey(fix)
        if (savedStateHandle.get<String>(KEY_LAUNCHED) == key) {
            // The system picker is already in front; its result will arrive here.
            _uiState.value = FolderAccessRepairUiState(request = fix)
            return
        }
        _uiState.value = FolderAccessRepairUiState(
            request = fix,
            pickRequest = ++pickCounter,
            initialFolderUri = fix.folderUri,
        )
    }

    private suspend fun applyAndRetry(workflow: Workflow, fix: FolderAccessFix, picked: Uri) {
        val updated = repair.applyPickedFolder(workflow, fix.nodeId, picked) ?: workflow
        val outcome = repair.retryBlockedRun(updated, fix)
        notifier.clearFailed()
        finish(retryMessage(outcome))
    }

    private fun finish(message: String? = null, openWorkflows: Boolean = false) {
        savedStateHandle.remove<String>(KEY_LAUNCHED)
        bus.clear()
        _uiState.update {
            it.copy(
                request = null,
                pendingDifferent = null,
                grantFailed = false,
                message = message,
                openWorkflows = openWorkflows,
            )
        }
    }

    private fun retryMessage(outcome: RetryOutcome): String = when (outcome) {
        is RetryOutcome.Queued -> buildString {
            append("Access restored — retrying ")
            append(
                when (outcome.documentNames.size) {
                    1 -> "\"${outcome.documentNames.single()}\""
                    else -> "${outcome.documentNames.size} documents"
                },
            )
            if (outcome.alreadyQueued > 0) {
                append(" (${outcome.alreadyQueued} already queued)")
            }
        }
        RetryOutcome.AlreadyQueued -> "Access restored — the failed runs are already queued"
        RetryOutcome.NothingToRetry -> "Access restored"
        RetryOutcome.StillNeedsAccess -> "Access restored — another folder still needs access"
    }

    private fun requestKey(fix: FolderAccessFix): String =
        "${fix.workflowId}:${fix.nodeId}:${fix.folderUri}"

    private companion object {
        const val KEY_LAUNCHED = "folder_access_repair_launched"
    }
}
