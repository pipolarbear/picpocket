package com.picpocket.app.drive.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

enum class SyncPhase {
    CHECKING,
    UPLOADING,
    DOWNLOADING,
    FINISHING,
}

/**
 * Progress of the currently running sync.
 *
 * [totalDocs] == 0 means the total is not known yet, so the UI shows an
 * indeterminate bar. Otherwise the fraction includes the current document's
 * page progress, which keeps the bar moving during a large single-document
 * upload or download.
 */
data class SyncProgress(
    val phase: SyncPhase,
    val completedDocs: Int = 0,
    val totalDocs: Int = 0,
    val pageDone: Int = 0,
    val pageTotal: Int = 0,
    val detail: String? = null,
) {
    val fraction: Float?
        get() = if (totalDocs <= 0) {
            null
        } else {
            val pages = if (pageTotal > 0) pageDone.toFloat() / pageTotal else 0f
            ((completedDocs + pages) / totalDocs).coerceIn(0f, 1f)
        }
}

/**
 * Shared, app-scoped progress so leaving and re-entering a screen (or showing
 * the Home bar) reads the same live value. The screen ViewModels only observe
 * this; the sync itself writes it from the application scope.
 */
@Singleton
class SyncProgressTracker @Inject constructor() {
    private val _progress = MutableStateFlow<SyncProgress?>(null)
    val progress: StateFlow<SyncProgress?> = _progress.asStateFlow()

    fun startChecking() {
        _progress.value = SyncProgress(
            phase = SyncPhase.CHECKING,
            detail = "Checking for changes…",
        )
    }

    fun beginDocuments(totalDocs: Int, detail: String? = null) {
        _progress.value = SyncProgress(
            phase = SyncPhase.CHECKING,
            totalDocs = totalDocs,
            detail = detail ?: "Checking for changes…",
        )
    }

    fun beginDoc(
        phase: SyncPhase,
        completedDocs: Int,
        totalDocs: Int,
        detail: String,
    ) {
        _progress.value = SyncProgress(
            phase = phase,
            completedDocs = completedDocs,
            totalDocs = totalDocs,
            detail = detail,
        )
    }

    fun finishDoc(completedDocs: Int, totalDocs: Int) {
        val current = _progress.value ?: return
        _progress.value = current.copy(
            completedDocs = completedDocs,
            totalDocs = totalDocs,
            pageDone = 0,
            pageTotal = 0,
        )
    }

    fun page(done: Int, total: Int) {
        val current = _progress.value ?: return
        _progress.value = current.copy(pageDone = done, pageTotal = total)
    }

    fun finishing(totalDocs: Int) {
        _progress.value = SyncProgress(
            phase = SyncPhase.FINISHING,
            completedDocs = totalDocs,
            totalDocs = totalDocs,
            detail = "Finishing up…",
        )
    }

    fun clear() {
        _progress.value = null
    }
}
