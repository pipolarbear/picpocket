package com.picpocket.app.domain.workflow

import android.net.Uri
import com.picpocket.app.data.repository.DocumentRepository
import com.picpocket.app.data.repository.WorkflowRepository
import com.picpocket.app.data.repository.WorkflowRun
import com.picpocket.app.domain.storage.FolderAccess
import com.picpocket.app.domain.workflow.model.ActionNode
import com.picpocket.app.domain.workflow.model.ActionParams
import com.picpocket.app.domain.workflow.model.FailureCode
import com.picpocket.app.domain.workflow.model.FolderAccessFix
import com.picpocket.app.domain.workflow.model.RunStatus
import com.picpocket.app.domain.workflow.model.TriggerEvent
import com.picpocket.app.domain.workflow.model.Workflow
import com.picpocket.app.domain.workflow.model.allNodes
import kotlinx.coroutines.flow.firstOrNull
import javax.inject.Inject
import javax.inject.Singleton

/** What happened when the app tried to retry the runs that the missing grant blocked. */
sealed interface RetryOutcome {
    data class Queued(
        val documentNames: List<String>,
        val alreadyQueued: Int = 0,
    ) : RetryOutcome
    data object AlreadyQueued : RetryOutcome
    data object NothingToRetry : RetryOutcome
    data object StillNeedsAccess : RetryOutcome
}

/**
 * Finds save-to-folder steps whose Android folder grant was lost, applies a
 * re-picked folder to the workflow, and queues the run that the missing grant
 * blocked. The folder picker itself lives in the UI; this class is the shared,
 * testable logic behind it.
 */
@Singleton
class FolderAccessRepair @Inject constructor(
    private val folderAccess: FolderAccess,
    private val workflowRepository: WorkflowRepository,
    private val documentRepository: DocumentRepository,
) {

    /** Every save step in [workflow] whose persisted folder grant is gone. */
    fun missingGrants(workflow: Workflow): List<FolderAccessFix> =
        workflow.allNodes().mapNotNull { node ->
            val params = node.params as? ActionParams.SaveToFolder ?: return@mapNotNull null
            if (params.folderUri.isBlank()) return@mapNotNull null
            val uri = runCatching { Uri.parse(params.folderUri) }.getOrNull() ?: return@mapNotNull null
            if (folderAccess.isPersisted(uri)) return@mapNotNull null
            FolderAccessFix(
                workflowId = workflow.id,
                workflowName = workflow.name,
                nodeId = node.id,
                folderUri = params.folderUri,
                folderName = params.displayName.ifBlank { folderAccess.displayName(uri) },
            )
        }

    /** True when Android still lists a grant for this stored folder URI. */
    fun hasAccess(folderUri: String): Boolean {
        val uri = runCatching { Uri.parse(folderUri) }.getOrNull() ?: return false
        return folderAccess.isPersisted(uri)
    }

    /** Takes a persistable read+write grant for a freshly picked folder. */
    fun takeGrant(picked: Uri): Boolean = folderAccess.takePersistable(picked)

    /** A user-facing name for a freshly picked folder. */
    fun displayName(picked: Uri): String = folderAccess.displayName(picked)

    /** True when [picked] is the same folder as [stored] (same provider and tree id). */
    fun isSameFolder(stored: String, picked: Uri): Boolean {
        val old = runCatching { Uri.parse(stored) }.getOrNull() ?: return false
        if (old.authority != picked.authority) return false
        val oldId = treeDocumentId(old) ?: return false
        return oldId == treeDocumentId(picked)
    }

    /** The id after the "tree" path segment, matching DocumentsContract.getTreeDocumentId. */
    private fun treeDocumentId(uri: Uri): String? {
        val segments = uri.pathSegments
        return if (segments.size >= 2 && segments[0] == "tree") segments[1] else null
    }

    /**
     * Stores [picked] on the save step [nodeId] and updates the workflow.
     * Returns null when the step no longer exists or is no longer a save step.
     */
    suspend fun applyPickedFolder(workflow: Workflow, nodeId: String, picked: Uri): Workflow? {
        val name = folderAccess.displayName(picked)
        val (roots, changed) = replaceFolder(workflow.roots, nodeId, picked, name)
        if (!changed) return null
        val updated = workflow.copy(roots = roots)
        workflowRepository.save(updated)
        return updated
    }

    /**
     * Queues every document whose latest run was blocked by the missing grant
     * and that still exists. The failure that opened the repair ([fix]) comes
     * first; older blocked documents follow so one repair clears the backlog.
     * Documents already waiting in the queue are counted but not added again.
     */
    suspend fun retryBlockedRun(workflow: Workflow, fix: FolderAccessFix): RetryOutcome {
        if (!workflow.enabled) return RetryOutcome.NothingToRetry
        if (missingGrants(workflow).isNotEmpty()) return RetryOutcome.StillNeedsAccess

        val candidates = mutableListOf<Candidate>()
        fix.documentId?.let {
            candidates += Candidate(it, fix.documentName, fix.trigger)
        }
        blockedRunsByDocument(workflow.id).forEach { run ->
            val id = run.documentId ?: return@forEach
            if (candidates.none { it.documentId == id }) {
                candidates += Candidate(id, run.documentName, run.trigger)
            }
        }

        val queued = mutableListOf<String>()
        var already = 0
        for (candidate in candidates) {
            val document = documentRepository.getDocument(candidate.documentId).getOrNull()
                ?: continue
            val pending = workflowRepository.listDeferred().any {
                it.workflowId == workflow.id && it.documentId == candidate.documentId
            }
            if (pending) {
                already++
                continue
            }
            val name = candidate.documentName ?: document.name
            workflowRepository.enqueueDeferred(
                workflow,
                candidate.trigger ?: TriggerEvent.MANUAL,
                candidate.documentId,
                name,
            )
            queued += name
        }
        return when {
            queued.isNotEmpty() -> RetryOutcome.Queued(queued, already)
            already > 0 -> RetryOutcome.AlreadyQueued
            else -> RetryOutcome.NothingToRetry
        }
    }

    /** The latest run per document, when that latest run was blocked by folder access. */
    private suspend fun blockedRunsByDocument(workflowId: Long): List<WorkflowRun> =
        workflowRepository.observeRuns(workflowId).firstOrNull().orEmpty()
            .filter { it.documentId != null }
            .sortedByDescending { it.startedAt }
            .distinctBy { it.documentId }
            .filter { run ->
                run.status in setOf(RunStatus.FAILURE, RunStatus.PARTIAL_FAILURE) &&
                    run.nodes.any {
                        it.failureCode == FailureCode.FOLDER_ACCESS_REVOKED ||
                            it.reason == LEGACY_REVOKED_REASON
                    }
            }

    private data class Candidate(
        val documentId: String,
        val documentName: String?,
        val trigger: TriggerEvent?,
    )

    private fun replaceFolder(
        nodes: List<ActionNode>,
        nodeId: String,
        picked: Uri,
        folderName: String,
    ): Pair<List<ActionNode>, Boolean> {
        var changed = false
        val updated = nodes.map { node ->
            if (node.id == nodeId && node.params is ActionParams.SaveToFolder) {
                changed = true
                node.copy(
                    params = node.params.copy(
                        folderUri = picked.toString(),
                        displayName = folderName,
                    ),
                )
            } else {
                val (children, childChanged) =
                    replaceFolder(node.children, nodeId, picked, folderName)
                if (childChanged) changed = true
                node.copy(children = children)
            }
        }
        return updated to changed
    }

    private companion object {
        /** Runs recorded before the failure code existed still use this exact reason. */
        const val LEGACY_REVOKED_REASON =
            "save-to-folder: folder access was revoked; pick it again"
    }
}
