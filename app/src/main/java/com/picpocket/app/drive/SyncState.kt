package com.picpocket.app.drive

sealed interface SyncState {
    data object Idle : SyncState
    data object Syncing : SyncState
    data class Error(val message: String) : SyncState
    /** A sync was requested but did not run; the reason is user-facing. */
    data class Skipped(val reason: String) : SyncState
    /** The previous process stopped before its sync finished. */
    data class Interrupted(val attemptAt: Long) : SyncState
}
