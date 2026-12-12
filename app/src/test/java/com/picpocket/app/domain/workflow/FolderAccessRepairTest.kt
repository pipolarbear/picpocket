package com.picpocket.app.domain.workflow

import android.net.Uri
import com.picpocket.app.data.FakeDocumentRepository
import com.picpocket.app.data.FakeWorkflowRepository
import com.picpocket.app.domain.storage.FakeFolderAccess
import com.picpocket.app.domain.workflow.model.ActionNode
import com.picpocket.app.domain.workflow.model.ActionParams
import com.picpocket.app.domain.workflow.model.ActionType
import com.picpocket.app.domain.workflow.model.FailureCode
import com.picpocket.app.domain.workflow.model.FolderAccessFix
import com.picpocket.app.domain.workflow.model.NodeResult
import com.picpocket.app.domain.workflow.model.NodeStatus
import com.picpocket.app.domain.workflow.model.RunResult
import com.picpocket.app.domain.workflow.model.RunStatus
import com.picpocket.app.domain.workflow.model.TriggerEvent
import com.picpocket.app.domain.workflow.model.Workflow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FolderAccessRepairTest {

    private val documents = FakeDocumentRepository()
    private val workflows = FakeWorkflowRepository()
    private val folders = FakeFolderAccess()
    private val repair = FolderAccessRepair(folders, workflows, documents)

    private val receiptFolder = "content://com.example.documents/tree/primary%3AReceipts"
    private val archiveFolder = "content://com.example.documents/tree/primary%3AArchive"

    private fun saveWorkflow(
        name: String = "Receipts",
        nodeId: String = "save",
        uri: String? = null,
        extra: ActionNode? = null,
    ): Workflow = Workflow(
        name = name,
        triggers = listOf(TriggerEvent.TAGGED),
        roots = listOfNotNull(
            ActionNode(
                id = nodeId,
                type = ActionType.SAVE_TO_FOLDER,
                params = ActionParams.SaveToFolder(uri ?: receiptFolder, "Receipts", redact = true),
            ),
            extra,
        ),
    )

    private suspend fun blockedRun(
        workflow: Workflow,
        documentId: String = "doc-1",
        legacy: Boolean = false,
        startedAt: Long = 0L,
        documentName: String = "Receipt",
    ) {
        workflows.recordRun(
            workflow = workflow,
            trigger = TriggerEvent.TAGGED,
            documentId = documentId,
            documentName = documentName,
            startedAt = startedAt,
            result = RunResult(
                RunStatus.FAILURE,
                listOf(
                    NodeResult(
                        nodeId = workflow.roots.first().id,
                        type = ActionType.SAVE_TO_FOLDER,
                        status = NodeStatus.FAILED,
                        reason = "save-to-folder: folder access was revoked; pick it again",
                        failureCode = if (legacy) null else FailureCode.FOLDER_ACCESS_REVOKED,
                    ),
                ),
            ),
        )
    }

    private fun fix(workflow: Workflow, documentId: String? = null): FolderAccessFix =
        FolderAccessFix(
            workflowId = workflow.id,
            workflowName = workflow.name,
            nodeId = workflow.roots.first().id,
            folderUri = receiptFolder,
            folderName = "Receipts",
            documentId = documentId,
            documentName = if (documentId != null) "Receipt" else null,
            trigger = if (documentId != null) TriggerEvent.TAGGED else null,
        )

    @Test
    fun `missing grants lists only save steps without a persisted grant`() {
        folders.persist(archiveFolder)
        val workflow = saveWorkflow(
            extra = ActionNode(
                id = "archive",
                type = ActionType.SAVE_TO_FOLDER,
                params = ActionParams.SaveToFolder(archiveFolder, "Archive"),
            ),
        )

        val missing = repair.missingGrants(workflow)

        assertEquals(1, missing.size)
        assertEquals("save", missing.single().nodeId)
        assertEquals(receiptFolder, missing.single().folderUri)
        assertEquals("Receipts", missing.single().folderName)
    }

    @Test
    fun `applying a picked folder updates the node and keeps redaction`() = runTest {
        folders.names[archiveFolder] = "Archive"
        val workflowId = workflows.save(saveWorkflow())
        val workflow = workflows.get(workflowId)!!
        folders.persist(archiveFolder)

        val updated = repair.applyPickedFolder(workflow, "save", Uri.parse(archiveFolder))

        val saved = workflows.get(workflowId)!!
        val params = saved.roots.single().params as ActionParams.SaveToFolder
        assertEquals(archiveFolder, params.folderUri)
        assertEquals("Archive", params.displayName)
        assertTrue(params.redact)
        assertEquals(archiveFolder, (updated!!.roots.single().params as ActionParams.SaveToFolder).folderUri)
    }

    @Test
    fun `applying to a step that no longer exists changes nothing`() = runTest {
        val workflowId = workflows.save(saveWorkflow())
        val workflow = workflows.get(workflowId)!!

        val updated = repair.applyPickedFolder(workflow, "gone", Uri.parse(archiveFolder))

        assertNull(updated)
        assertEquals(receiptFolder, (workflows.get(workflowId)!!.roots.single().params as ActionParams.SaveToFolder).folderUri)
    }

    @Test
    fun `same folder compares provider and tree document id`() {
        assertTrue(repair.isSameFolder(receiptFolder, Uri.parse(receiptFolder)))
        assertFalse(repair.isSameFolder(receiptFolder, Uri.parse(archiveFolder)))
        assertFalse(
            repair.isSameFolder(
                receiptFolder,
                Uri.parse("content://other.provider/tree/primary%3AReceipts"),
            ),
        )
    }

    @Test
    fun `retry queues the document from the last blocked run`() = runTest {
        val workflowId = workflows.save(saveWorkflow())
        val workflow = workflows.get(workflowId)!!
        folders.persist(receiptFolder)
        documents.seedDocument("doc-1", "Receipt")
        blockedRun(workflow)

        val outcome = repair.retryBlockedRun(workflow, fix(workflow))

        assertEquals(RetryOutcome.Queued(listOf("Receipt")), outcome)
        val queued = workflows.listDeferred().single()
        assertEquals("doc-1", queued.documentId)
        assertEquals(TriggerEvent.TAGGED, queued.trigger)
    }

    @Test
    fun `retry also finds runs recorded before the failure code existed`() = runTest {
        val workflowId = workflows.save(saveWorkflow())
        val workflow = workflows.get(workflowId)!!
        folders.persist(receiptFolder)
        documents.seedDocument("doc-1", "Receipt")
        blockedRun(workflow, legacy = true)

        assertEquals(
            RetryOutcome.Queued(listOf("Receipt")),
            repair.retryBlockedRun(workflow, fix(workflow)),
        )
        assertEquals("doc-1", workflows.listDeferred().single().documentId)
    }

    @Test
    fun `retry skips when another folder in the workflow still has no access`() = runTest {
        val workflowId = workflows.save(
            saveWorkflow(
                extra = ActionNode(
                    id = "archive",
                    type = ActionType.SAVE_TO_FOLDER,
                    params = ActionParams.SaveToFolder(archiveFolder, "Archive"),
                ),
            ),
        )
        val workflow = workflows.get(workflowId)!!
        folders.persist(receiptFolder)
        documents.seedDocument("doc-1", "Receipt")
        blockedRun(workflow)

        val outcome = repair.retryBlockedRun(workflow, fix(workflow))

        assertEquals(RetryOutcome.StillNeedsAccess, outcome)
        assertTrue(workflows.listDeferred().isEmpty())
    }

    @Test
    fun `retry skips a document that no longer exists`() = runTest {
        val workflowId = workflows.save(saveWorkflow())
        val workflow = workflows.get(workflowId)!!
        folders.persist(receiptFolder)
        blockedRun(workflow)

        assertEquals(RetryOutcome.NothingToRetry, repair.retryBlockedRun(workflow, fix(workflow)))
        assertTrue(workflows.listDeferred().isEmpty())
    }

    @Test
    fun `retry skips a deleted newer failure and queues the older existing one`() = runTest {
        val workflowId = workflows.save(saveWorkflow())
        val workflow = workflows.get(workflowId)!!
        folders.persist(receiptFolder)
        documents.seedDocument("doc-1", "Receipt")
        blockedRun(workflow, documentId = "doc-1", startedAt = 1L)
        blockedRun(workflow, documentId = "doc-gone", startedAt = 2L)

        val outcome = repair.retryBlockedRun(workflow, fix(workflow))

        assertEquals(RetryOutcome.Queued(listOf("Receipt")), outcome)
        assertEquals("doc-1", workflows.listDeferred().single().documentId)
    }

    @Test
    fun `retry does not duplicate an already queued run`() = runTest {
        val workflowId = workflows.save(saveWorkflow())
        val workflow = workflows.get(workflowId)!!
        folders.persist(receiptFolder)
        documents.seedDocument("doc-1", "Receipt")
        blockedRun(workflow)
        workflows.enqueueDeferred(workflow, TriggerEvent.TAGGED, "doc-1", "Receipt")

        assertEquals(RetryOutcome.AlreadyQueued, repair.retryBlockedRun(workflow, fix(workflow)))
        assertEquals(1, workflows.listDeferred().size)
    }
}
