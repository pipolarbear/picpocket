package com.picpocket.app.data.workflow

import android.content.Intent
import android.os.Bundle
import com.picpocket.app.domain.workflow.model.FolderAccessFix
import com.picpocket.app.domain.workflow.model.TriggerEvent

/** Reads and writes the folder-repair request carried by a notification tap. */
object FolderAccessFixIntent {

    private const val WORKFLOW_ID = "com.picpocket.app.extra.folder_fix.workflow_id"
    private const val WORKFLOW_NAME = "com.picpocket.app.extra.folder_fix.workflow_name"
    private const val NODE_ID = "com.picpocket.app.extra.folder_fix.node_id"
    private const val FOLDER_URI = "com.picpocket.app.extra.folder_fix.folder_uri"
    private const val FOLDER_NAME = "com.picpocket.app.extra.folder_fix.folder_name"
    private const val DOCUMENT_ID = "com.picpocket.app.extra.folder_fix.document_id"
    private const val DOCUMENT_NAME = "com.picpocket.app.extra.folder_fix.document_name"
    private const val TRIGGER = "com.picpocket.app.extra.folder_fix.trigger"

    fun put(intent: Intent, fix: FolderAccessFix) {
        intent.putExtra(WORKFLOW_ID, fix.workflowId)
        intent.putExtra(WORKFLOW_NAME, fix.workflowName)
        intent.putExtra(NODE_ID, fix.nodeId)
        intent.putExtra(FOLDER_URI, fix.folderUri)
        intent.putExtra(FOLDER_NAME, fix.folderName)
        intent.putExtra(DOCUMENT_ID, fix.documentId)
        intent.putExtra(DOCUMENT_NAME, fix.documentName)
        intent.putExtra(TRIGGER, fix.trigger?.value)
    }

    /** Saves the request into the activity state so a pending picker can finish after process death. */
    fun save(outState: Bundle, fix: FolderAccessFix) {
        outState.putLong(WORKFLOW_ID, fix.workflowId)
        outState.putString(WORKFLOW_NAME, fix.workflowName)
        outState.putString(NODE_ID, fix.nodeId)
        outState.putString(FOLDER_URI, fix.folderUri)
        outState.putString(FOLDER_NAME, fix.folderName)
        outState.putString(DOCUMENT_ID, fix.documentId)
        outState.putString(DOCUMENT_NAME, fix.documentName)
        outState.putString(TRIGGER, fix.trigger?.value)
    }

    fun read(intent: Intent?): FolderAccessFix? = read(intent?.extras)

    fun read(bundle: Bundle?): FolderAccessFix? {
        val state = bundle ?: return null
        val workflowId = state.getLong(WORKFLOW_ID, 0L)
        val nodeId = state.getString(NODE_ID)
        val folderUri = state.getString(FOLDER_URI)
        if (workflowId <= 0L || nodeId.isNullOrBlank() || folderUri.isNullOrBlank()) return null
        return FolderAccessFix(
            workflowId = workflowId,
            workflowName = state.getString(WORKFLOW_NAME).orEmpty(),
            nodeId = nodeId,
            folderUri = folderUri,
            folderName = state.getString(FOLDER_NAME).orEmpty().ifBlank { "Folder" },
            documentId = state.getString(DOCUMENT_ID),
            documentName = state.getString(DOCUMENT_NAME),
            trigger = state.getString(TRIGGER)?.let(TriggerEvent::from),
        )
    }
}
