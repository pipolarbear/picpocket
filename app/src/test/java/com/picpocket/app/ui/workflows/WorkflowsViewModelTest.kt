package com.picpocket.app.ui.workflows

import com.picpocket.app.data.FakeDocumentRepository
import com.picpocket.app.data.FakeWorkflowRepository
import com.picpocket.app.data.workflow.FolderAccessRepairBus
import com.picpocket.app.domain.storage.FakeFolderAccess
import com.picpocket.app.domain.workflow.FolderAccessRepair
import com.picpocket.app.domain.workflow.model.ActionNode
import com.picpocket.app.domain.workflow.model.ActionParams
import com.picpocket.app.domain.workflow.model.ActionType
import com.picpocket.app.domain.workflow.model.TriggerEvent
import com.picpocket.app.domain.workflow.model.Workflow
import com.picpocket.app.ui.screens.workflows.WorkflowsViewModel
import com.picpocket.app.util.MainCoroutineRule
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
class WorkflowsViewModelTest {

    @get:Rule
    val coroutineRule = MainCoroutineRule()

    private lateinit var repository: FakeWorkflowRepository
    private lateinit var folderAccess: FakeFolderAccess
    private lateinit var repairBus: FolderAccessRepairBus
    private lateinit var viewModel: WorkflowsViewModel

    @Before
    fun setUp() {
        repository = FakeWorkflowRepository()
        folderAccess = FakeFolderAccess()
        repairBus = FolderAccessRepairBus()
        viewModel = WorkflowsViewModel(
            workflowRepository = repository,
            folderRepair = FolderAccessRepair(
                folderAccess = folderAccess,
                workflowRepository = repository,
                documentRepository = FakeDocumentRepository(),
            ),
            repairBus = repairBus,
        )
    }

    private fun saveWorkflow(name: String, folderUri: String) = Workflow(
        name = name,
        triggers = listOf(TriggerEvent.DOC_CREATED),
        roots = listOf(
            ActionNode(
                id = "save",
                type = ActionType.SAVE_TO_FOLDER,
                params = ActionParams.SaveToFolder(folderUri, "Receipts"),
            ),
        ),
    )

    private fun workflow(name: String) = Workflow(
        name = name,
        triggers = listOf(TriggerEvent.DOC_CREATED),
        roots = listOf(ActionNode("a", ActionType.ZIP)),
    )

    @Test
    fun `lists workflows from the repository`() = runTest {
        repository.save(workflow("One"))
        repository.save(workflow("Two"))
        coroutineRule.dispatcher.scheduler.advanceUntilIdle()

        assertEquals(2, viewModel.uiState.value.workflows.size)
    }

    @Test
    fun `delete removes a workflow after confirmation`() = runTest {
        repository.save(workflow("One"))
        coroutineRule.dispatcher.scheduler.advanceUntilIdle()

        val stored = viewModel.uiState.value.workflows.single()
        viewModel.requestDelete(stored)
        assertTrue(viewModel.uiState.value.pendingDelete != null)
        viewModel.delete()
        coroutineRule.dispatcher.scheduler.advanceUntilIdle()

        assertTrue(viewModel.uiState.value.workflows.isEmpty())
    }

    @Test
    fun `undo delete restores the workflow`() = runTest {
        repository.save(workflow("One"))
        coroutineRule.dispatcher.scheduler.advanceUntilIdle()

        val stored = viewModel.uiState.value.workflows.single()
        viewModel.requestDelete(stored)
        viewModel.delete()
        coroutineRule.dispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value.workflows.isEmpty())

        viewModel.undoDelete()
        coroutineRule.dispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value.workflows.isNotEmpty())
    }

    @Test
    fun `clone adds a copy`() = runTest {
        val id = repository.save(workflow("One"))
        coroutineRule.dispatcher.scheduler.advanceUntilIdle()

        viewModel.clone(id)
        coroutineRule.dispatcher.scheduler.advanceUntilIdle()

        val names = viewModel.uiState.value.workflows.map { it.name }
        assertEquals(2, names.size)
        assertTrue("copy present", names.contains("One copy"))
    }

    @Test
    fun `setEnabled toggles the workflow`() = runTest {
        val id = repository.save(workflow("One"))
        coroutineRule.dispatcher.scheduler.advanceUntilIdle()

        viewModel.setEnabled(id, false)
        coroutineRule.dispatcher.scheduler.advanceUntilIdle()

        assertFalse(viewModel.uiState.value.workflows.single().enabled)
    }

    @Test
    fun `openEditor sets editor state`() {
        viewModel.openEditor(7L)
        assertTrue(viewModel.uiState.value.showEditor)
        assertEquals(7L, viewModel.uiState.value.editorWorkflowId)
        viewModel.closeEditor()
        assertFalse(viewModel.uiState.value.showEditor)
    }

    @Test
    fun `a save step without a grant shows a repair warning`() = runTest {
        val folder = "content://com.example.documents/tree/primary%3AReceipts"
        repository.save(saveWorkflow("Receipts", folder))
        coroutineRule.dispatcher.scheduler.advanceUntilIdle()

        val warning = viewModel.uiState.value.missingFolderGrants.single()
        assertEquals("Receipts", warning.folderName)
        assertEquals("Receipts", warning.workflowName)

        folderAccess.persist(folder)
        viewModel.refreshFolderGrants()
        assertTrue(viewModel.uiState.value.missingFolderGrants.isEmpty())
    }

    @Test
    fun `requesting a repair hands it to the repair host`() = runTest {
        val folder = "content://com.example.documents/tree/primary%3AReceipts"
        repository.save(saveWorkflow("Receipts", folder))
        coroutineRule.dispatcher.scheduler.advanceUntilIdle()

        viewModel.requestRepair(viewModel.uiState.value.missingFolderGrants.single())

        assertEquals(folder, repairBus.requests.value?.folderUri)
    }
}
