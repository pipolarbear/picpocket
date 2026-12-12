package com.picpocket.app.domain.workflow.model

/**
 * A save-to-folder step that needs its Android folder permission restored.
 * [documentId]/[documentName]/[trigger] are set when the fix comes from a
 * failed run; they let the repair retry that exact run afterwards.
 */
data class FolderAccessFix(
    val workflowId: Long,
    val workflowName: String,
    val nodeId: String,
    val folderUri: String,
    val folderName: String,
    val documentId: String? = null,
    val documentName: String? = null,
    val trigger: TriggerEvent? = null,
)

/** The folder repair offered by [result], when a save step lost its grant. */
fun Workflow.folderAccessFix(
    result: RunResult,
    documentId: String? = null,
    documentName: String? = null,
    trigger: TriggerEvent? = null,
): FolderAccessFix? {
    val failed = result.nodes.firstOrNull {
        it.failureCode == FailureCode.FOLDER_ACCESS_REVOKED
    } ?: return null
    val node = allNodes().firstOrNull { it.id == failed.nodeId } ?: return null
    val params = node.params as? ActionParams.SaveToFolder ?: return null
    return FolderAccessFix(
        workflowId = id,
        workflowName = name,
        nodeId = node.id,
        folderUri = params.folderUri,
        folderName = params.displayName.ifBlank { "Folder" },
        documentId = documentId,
        documentName = documentName,
        trigger = trigger,
    )
}
