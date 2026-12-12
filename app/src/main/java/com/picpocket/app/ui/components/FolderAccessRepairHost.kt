package com.picpocket.app.ui.components

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * Invisible host for folder repairs. When a notification tap (or the workflows
 * warning) asks for a folder, it opens the system picker already inside that
 * folder; dialogs only appear for a different folder or a failed grant.
 */
@Composable
fun FolderAccessRepairHost(
    authenticated: Boolean,
    onOpenWorkflows: () -> Unit,
    viewModel: FolderAccessRepairViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val picker = rememberLauncherForActivityResult(OpenDocumentTreeAt()) { uri ->
        viewModel.onFolderPicked(uri)
    }

    LaunchedEffect(state.pickRequest, authenticated) {
        if (!authenticated || state.pickRequest <= 0L) return@LaunchedEffect
        viewModel.onPickerLaunching()
        picker.launch(state.initialFolderUri?.takeIf { it.isNotBlank() }?.let(Uri::parse))
    }

    LaunchedEffect(state.message) {
        val message = state.message ?: return@LaunchedEffect
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        viewModel.consumeMessage()
    }

    LaunchedEffect(state.openWorkflows) {
        if (!state.openWorkflows) return@LaunchedEffect
        onOpenWorkflows()
        viewModel.onWorkflowsOpened()
    }

    state.pendingDifferent?.let { pending ->
        AlertDialog(
            onDismissRequest = viewModel::cancelDifferentFolder,
            title = { Text("Use a different folder?") },
            text = {
                val old = state.request?.folderName ?: "its old folder"
                Text(
                    "This workflow saved to \"$old\". Use \"${pending.name}\" " +
                        "for future files instead?",
                )
            },
            confirmButton = {
                TextButton(onClick = viewModel::confirmDifferentFolder) { Text("Use folder") }
            },
            dismissButton = {
                TextButton(onClick = viewModel::cancelDifferentFolder) { Text("Cancel") }
            },
        )
    }

    if (state.grantFailed) {
        AlertDialog(
            onDismissRequest = viewModel::cancelGrantFailed,
            title = { Text("Couldn't keep access") },
            text = {
                Text(
                    "Android didn't let PicPocket keep access to that folder. " +
                        "Try choosing it again.",
                )
            },
            confirmButton = {
                TextButton(onClick = viewModel::retryPick) { Text("Try again") }
            },
            dismissButton = {
                TextButton(onClick = viewModel::cancelGrantFailed) { Text("Cancel") }
            },
        )
    }
}
