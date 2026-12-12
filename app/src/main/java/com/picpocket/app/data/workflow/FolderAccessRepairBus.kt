package com.picpocket.app.data.workflow

import com.picpocket.app.domain.workflow.model.FolderAccessFix
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Hands one folder-repair request at a time from a notification or the
 * workflows list to the repair host that opens the system folder picker.
 */
@Singleton
class FolderAccessRepairBus @Inject constructor() {

    private val _requests = MutableStateFlow<FolderAccessFix?>(null)
    val requests: StateFlow<FolderAccessFix?> = _requests.asStateFlow()

    fun request(fix: FolderAccessFix) {
        _requests.value = fix
    }

    fun clear() {
        _requests.value = null
    }
}
