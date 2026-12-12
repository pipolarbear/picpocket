package com.picpocket.app.ui.components

import android.app.Application
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.picpocket.app.data.FakeDocumentRepository
import com.picpocket.app.data.FakeWorkflowRepository
import com.picpocket.app.data.workflow.FolderAccessRepairBus
import com.picpocket.app.data.workflow.WorkflowRunNotifier
import com.picpocket.app.domain.storage.FakeFolderAccess
import com.picpocket.app.domain.workflow.FolderAccessRepair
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
import com.picpocket.app.util.MainCoroutineRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class FolderAccessRepairViewModelTest {

    @get:Rule
    val coroutineRule = MainCoroutineRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val documents = FakeDocumentRepository()
    private val workflows = FakeWorkflowRepository()
    private val folders = FakeFolderAccess()
    private val bus = FolderAccessRepairBus()
    private lateinit var viewModel: FolderAccessRepairViewModel

    private val receiptFolder = "content://com.example.documents/tree/primary%3AReceipts"
    private val archiveFolder = "content://com.example.documents/tree/primary%3AArchive"

    @Before
    fun setUp() {
        viewModel = FolderAccessRepairViewModel(
            repository = workflows,
            repair = FolderAccessRepair(folders, workflows, documents),
            bus = bus,
            notifier = WorkflowRunNotifier(app),
            savedStateHandle = SavedStateHandle(),
        )
    }

    private suspend fun seedBlockedWorkflow(): Workflow {
        val workflowId = workflows.save(
            Workflow(
                name = "Receipts",
                triggers = listOf(TriggerEvent.TAGGED),
                roots = listOf(
                    ActionNode(
                        id = "save",
                        type = ActionType.SAVE_TO_FOLDER,
                        params = ActionParams.SaveToFolder(receiptFolder, "Receipts"),
                    ),
                ),
            ),
        )
        val workflow = workflows.get(workflowId)!!
        documents.seedDocument("doc-1", "Receipt")
        workflows.recordRun(
            workflow = workflow,
            trigger = TriggerEvent.TAGGED,
            documentId = "doc-1",
            documentName = "Receipt",
            startedAt = 0L,
            result = RunResult(
                RunStatus.FAILURE,
                listOf(
                    NodeResult(
                        nodeId = "save",
                        type = ActionType.SAVE_TO_FOLDER,
                        status = NodeStatus.FAILED,
                        reason = "save-to-folder: folder access was revoked; pick it again",
                        failureCode = FailureCode.FOLDER_ACCESS_REVOKED,
                    ),
                ),
            ),
        )
        folders.names[receiptFolder] = "Receipts"
        return workflow
    }

    private fun fix(workflow: Workflow, withDocument: Boolean = true): FolderAccessFix =
        FolderAccessFix(
            workflowId = workflow.id,
            workflowName = workflow.name,
            nodeId = "save",
            folderUri = receiptFolder,
            folderName = "Receipts",
            documentId = if (withDocument) "doc-1" else null,
            documentName = if (withDocument) "Receipt" else null,
            trigger = if (withDocument) TriggerEvent.TAGGED else null,
        )

    @Test
    fun `a request asks the host to open the picker`() = runTest {
        val workflow = seedBlockedWorkflow()

        bus.request(fix(workflow))
        advanceUntilIdle()

        assertEquals(1L, viewModel.uiState.value.pickRequest)
        assertEquals(receiptFolder, viewModel.uiState.value.initialFolderUri)
        assertNotNull(viewModel.uiState.value.request)
        assertTrue(workflows.listDeferred().isEmpty())
    }

    @Test
    fun `a second request launches the picker again`() = runTest {
        val workflow = seedBlockedWorkflow()
        bus.request(fix(workflow))
        advanceUntilIdle()
        viewModel.onFolderPicked(null)
        advanceUntilIdle()

        bus.request(fix(workflow))
        advanceUntilIdle()

        assertEquals(2L, viewModel.uiState.value.pickRequest)
        assertNotNull(viewModel.uiState.value.request)
    }

    @Test
    fun `a grant that is already held skips the picker and retries`() = runTest {
        val workflow = seedBlockedWorkflow()
        folders.persist(receiptFolder)

        bus.request(fix(workflow))
        advanceUntilIdle()

        assertEquals(0L, viewModel.uiState.value.pickRequest)
        assertEquals("doc-1", workflows.listDeferred().single().documentId)
        assertTrue(viewModel.uiState.value.message!!.contains("retrying"))
        assertNull(bus.requests.value)
    }

    @Test
    fun `picking the same folder updates the workflow and queues the run`() = runTest {
        val workflow = seedBlockedWorkflow()
        bus.request(fix(workflow))
        advanceUntilIdle()
        viewModel.onPickerLaunching()

        viewModel.onFolderPicked(Uri.parse(receiptFolder))
        advanceUntilIdle()

        val params = workflows.get(workflow.id)!!.roots.single().params as ActionParams.SaveToFolder
        assertEquals(receiptFolder, params.folderUri)
        assertEquals("Receipts", params.displayName)
        assertEquals("doc-1", workflows.listDeferred().single().documentId)
        assertTrue(viewModel.uiState.value.message!!.contains("retrying"))
        assertNull(viewModel.uiState.value.request)
        assertNull(bus.requests.value)
    }

    @Test
    fun `a different folder waits for confirmation before changing the workflow`() = runTest {
        val workflow = seedBlockedWorkflow()
        bus.request(fix(workflow))
        advanceUntilIdle()

        viewModel.onFolderPicked(Uri.parse(archiveFolder))
        advanceUntilIdle()

        assertNotNull(viewModel.uiState.value.pendingDifferent)
        assertEquals(receiptFolder, (workflows.get(workflow.id)!!.roots.single().params as ActionParams.SaveToFolder).folderUri)
        assertTrue(workflows.listDeferred().isEmpty())

        viewModel.confirmDifferentFolder()
        advanceUntilIdle()

        assertEquals(archiveFolder, (workflows.get(workflow.id)!!.roots.single().params as ActionParams.SaveToFolder).folderUri)
        assertEquals("doc-1", workflows.listDeferred().single().documentId)
        assertNull(viewModel.uiState.value.pendingDifferent)
    }

    @Test
    fun `cancelling a different folder leaves the workflow alone`() = runTest {
        val workflow = seedBlockedWorkflow()
        bus.request(fix(workflow))
        advanceUntilIdle()
        viewModel.onFolderPicked(Uri.parse(archiveFolder))
        advanceUntilIdle()

        viewModel.cancelDifferentFolder()
        advanceUntilIdle()

        assertEquals(receiptFolder, (workflows.get(workflow.id)!!.roots.single().params as ActionParams.SaveToFolder).folderUri)
        assertTrue(workflows.listDeferred().isEmpty())
        assertTrue(viewModel.uiState.value.openWorkflows)
        assertNull(viewModel.uiState.value.request)
    }

    @Test
    fun `a grant that cannot be kept offers another try`() = runTest {
        val workflow = seedBlockedWorkflow()
        folders.takeResult = false
        bus.request(fix(workflow))
        advanceUntilIdle()

        viewModel.onFolderPicked(Uri.parse(receiptFolder))
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.grantFailed)
        assertFalse(workflows.listDeferred().isNotEmpty())
        assertEquals(receiptFolder, (workflows.get(workflow.id)!!.roots.single().params as ActionParams.SaveToFolder).folderUri)

        viewModel.retryPick()
        assertFalse(viewModel.uiState.value.grantFailed)
        assertEquals(2L, viewModel.uiState.value.pickRequest)
    }

    @Test
    fun `cancelling the picker asks for the workflows screen`() = runTest {
        val workflow = seedBlockedWorkflow()
        bus.request(fix(workflow))
        advanceUntilIdle()

        viewModel.onFolderPicked(null)
        advanceUntilIdle()

        assertTrue(viewModel.uiState.value.openWorkflows)
        assertNull(viewModel.uiState.value.request)
        assertNull(bus.requests.value)
    }

    @Test
    fun `a warning without a document retries the last blocked run`() = runTest {
        val workflow = seedBlockedWorkflow()
        bus.request(fix(workflow, withDocument = false))
        advanceUntilIdle()

        viewModel.onFolderPicked(Uri.parse(receiptFolder))
        advanceUntilIdle()

        assertEquals("doc-1", workflows.listDeferred().single().documentId)
    }
}
