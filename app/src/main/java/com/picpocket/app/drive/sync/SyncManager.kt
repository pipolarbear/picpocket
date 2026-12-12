package com.picpocket.app.drive.sync

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.Settings
import com.picpocket.app.debug.Category
import com.picpocket.app.debug.Tracing
import com.picpocket.app.data.model.LocalContentPolicy
import com.picpocket.app.di.ApplicationScope
import com.picpocket.app.data.repository.DocumentRepository
import com.picpocket.app.data.store.DocumentContentPolicyStore
import com.picpocket.app.data.store.DocumentStore
import com.picpocket.app.data.store.MetadataNaming
import com.picpocket.app.drive.DriveAuthManager
import com.picpocket.app.drive.DriveAuthState
import com.picpocket.app.drive.DriveConnectivityChecker
import com.picpocket.app.drive.EncryptionManager
import com.picpocket.app.drive.PassphraseStore
import com.picpocket.app.drive.SyncState
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SyncManager @Inject constructor(
    private val driveAuthManager: DriveAuthManager,
    private val documentRepository: DocumentRepository,
    private val documentStore: DocumentStore,
    private val uploadEngine: UploadEngine,
    private val downloadEngine: DownloadEngine,
    private val localDriveIndex: LocalDriveIndex,
    private val driveConnectivityChecker: DriveConnectivityChecker,
    private val defaultSyncScheduler: DefaultSyncScheduler,
    private val driveFileManager: DriveFileManager,
    private val deviceRegistry: DeviceRegistry,
    private val encryptionManager: EncryptionManager,
    private val passphraseStore: PassphraseStore,
    private val retryHandler: RetryHandler,
    private val syncSettings: SyncSettings,
    private val syncMutex: SyncMutex,
    private val retentionManager: LocalRetentionManager,
    private val contentPolicy: DocumentContentPolicyStore,
    private val progressTracker: SyncProgressTracker,
    @ApplicationScope private val appScope: CoroutineScope,
    @ApplicationContext private val context: Context,
) {
    private val _syncState = MutableStateFlow<SyncState>(SyncState.Idle)
    val syncState: StateFlow<SyncState> = _syncState.asStateFlow()

    /** Live progress for the currently running sync; app-scoped, not screen-scoped. */
    val syncProgress: StateFlow<SyncProgress?> get() = progressTracker.progress

    private var isSyncing = false
    /** Set after an interrupted sync; forces a full page re-upload for that doc. */
    private var repairDocId: String? = null
    private var repairAction: String? = null

    fun isSyncConfigured(): Boolean = syncSettings.syncEnabled && localDriveIndex.hasValidFolder()

    /**
     * Starts a sync that outlives the triggering screen. UI actions, setup and
     * the join flow must use this instead of a ViewModel-scoped performSync.
     */
    fun startSync(forceEvict: Boolean = false) {
        retryHandler.reset()
        appScope.launch { performSync(forceEvict = forceEvict) }
    }

    /** Serializes local page-file writes between a full sync, on-demand pulls and stashing. */
    private val localContentMutex = Mutex()

    init {
        defaultSyncScheduler.setSyncCallback { performSync() }
        ensureDeviceRegistered()
        repairDocId = syncSettings.repairDocId
        repairAction = syncSettings.repairAction
        recoverInterruptedSync()
    }

    /**
     * A hard process kill skips [performSync]'s finally block, so the persisted
     * in-progress marker stays set. Report the interrupted attempt and start one
     * recovery sync once the folder/auth state has had a moment to load.
     */
    private fun recoverInterruptedSync() {
        if (!syncSettings.syncAttemptInProgress) return
        val inFlightDoc = syncSettings.syncInFlightDocId
        val inFlightAction = syncSettings.syncInFlightAction
        if (inFlightDoc != null) {
            repairDocId = inFlightDoc
            repairAction = inFlightAction
            // Persist the repair separately: clearing the in-flight journal
            // must not lose the force-upload context if this recovery dies too.
            syncSettings.setRepair(inFlightDoc, inFlightAction)
        }
        syncSettings.setSyncInFlight(null, null)
        val attemptAt = syncSettings.lastSyncAttemptAt
        syncSettings.finishSyncAttempt(
            SyncOutcome.INTERRUPTED,
            "The app stopped before the sync finished.",
        )
        _syncState.value = SyncState.Interrupted(attemptAt)
        if (syncSettings.syncEnabled && localDriveIndex.hasValidFolder()) {
            appScope.launch {
                delay(RECOVERY_SYNC_DELAY_MS)
                startSync()
            }
        }
    }

    /** A condition prevented the sync from running; surface the reason. */
    private fun skipSync(reason: String) {
        syncSettings.beginSyncAttempt()
        syncSettings.finishSyncAttempt(SyncOutcome.SKIPPED, reason)
        _syncState.value = SyncState.Skipped(reason)
    }

    private fun getDeviceName(): String {
        val systemName = try {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        } catch (_: Exception) { null }
        return if (!systemName.isNullOrBlank()) systemName else Build.MODEL
    }

    private fun ensureDeviceRegistered() {
        if (localDriveIndex.getLocalDeviceId().isBlank()) {
            val deviceId = java.util.UUID.randomUUID().toString()
            localDriveIndex.setLocalDeviceId(deviceId)
            localDriveIndex.setDevice(
                deviceId,
                DeviceInfo(
                    name = getDeviceName(),
                    firstSeen = System.currentTimeMillis(),
                    lastSeen = System.currentTimeMillis(),
                ),
            )
        }
    }

    suspend fun performSync(forceEvict: Boolean = false) {
        if (!syncSettings.syncEnabled) { Tracing.d(Category.DRIVE_API, TAG, "performSync: sync disabled"); return }
        val authState = driveAuthManager.authState.value
        if (authState !is DriveAuthState.Connected) {
            Tracing.d(Category.DRIVE_API, TAG, "performSync: not connected (${authState::class.simpleName})")
            skipSync("Not signed in")
            return
        }
        if (!driveConnectivityChecker.isNetworkAvailable()) {
            Tracing.d(Category.DRIVE_API, TAG, "performSync: no network")
            skipSync("No network connection")
            return
        }
        if (isSyncing) { Tracing.d(Category.DRIVE_API, TAG, "performSync: already syncing"); return }
        if (!localDriveIndex.hasValidFolder()) {
            Tracing.d(Category.DRIVE_API, TAG, "performSync: no folder configured")
            val reason = "No folder configured"
            syncSettings.finishSyncAttempt(SyncOutcome.FAILED, reason)
            _syncState.value = SyncState.Error(reason)
            return
        }

        // Cache the persisted passphrase: a sync (e.g. from the background worker)
        // can run before any screen loads it, and encryption plus the verifier
        // depend on the cached value.
        cachePassphraseIfNeeded()

        Tracing.d(Category.DRIVE_API, TAG, "performSync: starting rootFolderId='${localDriveIndex.getRootFolderId()}'")
        syncSettings.beginSyncAttempt()
        var outcome = SyncOutcome.FAILED
        var outcomeReason: String? = "Sync did not finish"
        isSyncing = true
        _syncState.value = SyncState.Syncing
        progressTracker.startChecking()
        try {
            syncMutex.initialize()
            if (!syncMutex.acquire()) {
                Tracing.d(Category.DRIVE_API, TAG, "performSync: mutex locked by another device")
                outcome = SyncOutcome.SKIPPED
                outcomeReason = "Another device is syncing"
                syncSettings.finishSyncAttempt(SyncOutcome.SKIPPED, outcomeReason)
                _syncState.value = SyncState.Skipped(outcomeReason)
                return
            }
            var uploadFailure: String? = null
            coroutineScope {
                // Renew the lock lease for the whole sync: a sync longer than
                // the stale timeout would otherwise look crashed and be taken
                // over mid-upload. This only rewrites our own token file; it
                // never aborts or interferes with the sync.
                val heartbeatJob = launch(Dispatchers.IO) {
                    while (isActive) {
                        delay(HEARTBEAT_INTERVAL_MS)
                        syncMutex.heartbeat()
                    }
                }
                try {
                    withContext(Dispatchers.IO) {
                retryHandler.waitBeforeRetry()
                Tracing.d(Category.DRIVE_API, TAG, "performSync: waitBeforeRetry done")

                val localDocs = documentStore.listDocuments().getOrDefault(emptyList())
                Tracing.d(Category.STORE_STATE, TAG, "performSync: localDocs count=${localDocs.size}")

                refreshSafCache()

                Tracing.d(Category.DRIVE_FILES, TAG, "performSync: prefetching remote file tree...")
                val remoteCache = driveFileManager.prefetchRemoteFiles(
                    localDriveIndex.getRootTreeUri()
                )

                Tracing.d(Category.DRIVE_FILES, TAG, "performSync: listing remote docs...")
                val remoteDocs = downloadEngine.listRemoteDocuments(remoteCache)

                val gatingError = applyGating(remoteDocs)
                if (gatingError != null) {
                    outcome = SyncOutcome.FAILED
                    outcomeReason = gatingError
                    syncSettings.finishSyncAttempt(SyncOutcome.FAILED, gatingError)
                    _syncState.value = SyncState.Error(gatingError)
                    throw SyncAborted()
                }

                val excludeIds = localDocs.filter { it.syncExclude || remoteDocs.any { r -> r.docId == it.id && r.isDeleted } }.map { it.id }.toSet()

                localContentMutex.withLock {
                    reconcile(localDocs, remoteDocs, excludeIds, remoteCache, { reason ->
                        uploadFailure = reason
                    })
                }

                deviceRegistry.detectOrphans(localDocs, remoteDocs, remoteCache)

                deviceRegistry.syncRegistryToDrive(encryptionManager.isEncryptionEnabled)

                if (uploadFailure == null) {
                    retryHandler.onSuccess()
                    localContentMutex.withLock {
                        retentionManager.enforce(
                            localDocs, remoteDocs, excludeIds, forceAll = forceEvict,
                        )
                    }
                }

                documentRepository.notifyDocumentsChanged()
                }
                } finally {
                    heartbeatJob.cancel()
                }
                val failure = uploadFailure
                if (failure != null) {
                    outcome = SyncOutcome.FAILED
                    outcomeReason = failure
                    syncSettings.finishSyncAttempt(SyncOutcome.FAILED, failure)
                    _syncState.value = SyncState.Error(failure)
                    return@coroutineScope
                }
                outcome = SyncOutcome.COMPLETED
                outcomeReason = null
                repairDocId = null
                repairAction = null
                syncSettings.finishSyncAttempt(SyncOutcome.COMPLETED)
                _syncState.value = SyncState.Idle
                Tracing.d(Category.DRIVE_API, TAG, "performSync: complete")
            }
        } catch (_: SyncAborted) {
            // outcome/reason already set by gating code, fall through
        } catch (e: Exception) {
            retryHandler.onFailure()
            outcome = SyncOutcome.FAILED
            outcomeReason = e.message ?: "Sync failed"
            syncSettings.finishSyncAttempt(SyncOutcome.FAILED, outcomeReason)
            _syncState.value = SyncState.Error(outcomeReason ?: "Sync failed")
            Tracing.d(Category.DRIVE_API, TAG, "performSync: error ${e.message}")
        } finally {
            // A screen-scoped ViewModel can be destroyed while the sync is
            // finishing. Cancelling release() used to abort the suspending SAF
            // delete and skip `isSyncing = false`, leaving every later sync
            // rejected with "already syncing" until the process restarts.
            try {
                withContext(NonCancellable) { syncMutex.release() }
            } catch (e: Exception) {
                Tracing.w(Category.DRIVE_API, TAG, "performSync: mutex release failed: ${e.message}")
            } finally {
                syncSettings.finishSyncAttempt(outcome, outcomeReason)
                progressTracker.clear()
                isSyncing = false
            }
        }
    }

    private fun cachePassphraseIfNeeded() {
        if (!encryptionManager.isEncryptionEnabled) {
            passphraseStore.getPassphrase()?.takeIf { it.isNotBlank() }?.let { encryptionManager.setPassphrase(it) }
        }
    }

    /**
     * Shared encryption gating for full syncs and on-demand pulls. Returns a
     * user-facing error, or null when the sync may proceed.
     */
    private suspend fun applyGating(remoteDocs: List<DownloadEngine.RemoteDocument>): String? {
        deviceRegistry.syncRegistryFromDrive()
        val remoteEncrypted = deviceRegistry.remoteEncrypted
        val passphraseSet = encryptionManager.isEncryptionEnabled
        val remoteCount = remoteDocs.maxOfOrNull { it.passphrase } ?: 0
        val localCount = localDriveIndex.passphraseCount

        Tracing.d(
            Category.DRIVE_API, TAG,
            "performSync: gating remoteEncrypted=$remoteEncrypted passphraseSet=$passphraseSet localCount=$localCount remoteCount=$remoteCount remoteDocsSize=${remoteDocs.size}",
        )
        if (remoteEncrypted && !passphraseSet) {
            Tracing.w(Category.DRIVE_API, TAG, "performSync: Drive encrypted, passphrase required")
            return "This Drive is encrypted. Enter your passphrase to sync."
        }
        if (passphraseSet && localCount < remoteCount) {
            Tracing.w(Category.DRIVE_API, TAG, "performSync: stale passphrase generation (local $localCount < remote $remoteCount)")
            return "Wrong passphrase. Sync disabled until corrected."
        }
        if (localCount < remoteCount) {
            localDriveIndex.passphraseCount = remoteCount
        }
        return null
    }

    /**
     * Downloads one cloud-only document's latest metadata and page files.
     * Called when the user opens it; safe to call repeatedly.
     */
    suspend fun ensureContentLocal(documentId: String): Result<Unit> = localContentMutex.withLock {
        if (!documentStore.isContentStashed(documentId)) {
            documentRepository.markDocumentAccessed(documentId)
            return@withLock Result.success(Unit)
        }
        if (!syncSettings.syncEnabled) {
            return@withLock Result.failure(Exception("Sync is not enabled."))
        }
        if (driveAuthManager.authState.value !is DriveAuthState.Connected) {
            return@withLock Result.failure(Exception("Sync is not connected."))
        }
        if (!driveConnectivityChecker.isNetworkAvailable()) {
            return@withLock Result.failure(Exception("No network connection."))
        }
        if (!localDriveIndex.hasValidFolder()) {
            return@withLock Result.failure(Exception("No sync folder is configured."))
        }

        cachePassphraseIfNeeded()
        val treeUri = localDriveIndex.getRootTreeUri()
        val remoteCache = driveFileManager.prefetchRemoteFiles(treeUri)
        val remoteDocs = downloadEngine.listRemoteDocuments(remoteCache)
        val gating = applyGating(remoteDocs)
        if (gating != null) return@withLock Result.failure(Exception(gating))

        val remote = remoteDocs.find { it.docId == documentId }
            ?: return@withLock Result.failure(Exception("This document is no longer on the Drive."))
        if (remote.isDeleted) {
            return@withLock Result.failure(Exception("This document was removed from the Drive."))
        }
        if (remote.metadata == null) {
            return@withLock Result.failure(Exception("The document metadata could not be read from the Drive."))
        }
        if (documentStore.metadataVersion(documentId) > remote.version) {
            return@withLock Result.failure(Exception("This document has local changes that are not synced."))
        }
        if (!downloadEngine.pullDocument(remote, remoteCache)) {
            return@withLock Result.failure(Exception("Could not download this document."))
        }

        documentRepository.markDocumentAccessed(documentId)
        documentRepository.notifyDocumentsChanged()
        Tracing.d(Category.DRIVE_FILES, TAG, "ensureContentLocal: doc=$documentId downloaded")
        Result.success(Unit)
    }

    /**
     * Pulls every cloud-only document locally. Used before a passphrase change:
     * the remote pages still use the old key, so they must be decrypted and
     * re-encrypted while that key is still active.
     */
    suspend fun materializeCloudOnly(): Result<Int> {
        if (isSyncing) return Result.failure(Exception("A sync is already running."))
        isSyncing = true
        _syncState.value = SyncState.Syncing
        try {
            val docs = documentStore.listDocuments().getOrElse { return Result.failure(it) }
            val stashed = docs.filter { documentStore.isContentStashed(it.id) }
            if (stashed.isEmpty()) return Result.success(0)
            var count = 0
            for (doc in stashed) {
                ensureContentLocal(doc.id).getOrElse { return Result.failure(it) }
                count++
            }
            return Result.success(count)
        } finally {
            isSyncing = false
            _syncState.value = SyncState.Idle
        }
    }

    private suspend fun reconcile(
        localDocs: List<com.picpocket.app.data.store.StoredDocument>,
        remoteDocs: List<DownloadEngine.RemoteDocument>,
        excludeIds: Set<String>,
        remoteCache: Map<String, List<androidx.documentfile.provider.DocumentFile>>?,
        onFailure: (String) -> Unit,
    ) {
        val currentCount = localDriveIndex.passphraseCount
        val localIds = localDocs.map { it.id }.toSet()
        val remoteOnlyDocs = remoteDocs.filter {
            !it.isDeleted && it.docId !in excludeIds && it.docId !in localIds && it.metadata != null
        }
        val totalDocs = localDocs.count { it.id !in excludeIds } + remoteOnlyDocs.size
        var completedDocs = 0
        progressTracker.beginDocuments(totalDocs)

        for (local in localDocs) {
            if (local.id in excludeIds) {
                Tracing.d(Category.DRIVE_FILES, TAG, "reconcile: doc=${local.id} excluded")
                continue
            }
            val remote = remoteDocs.find { it.docId == local.id }
            val localVersion = documentStore.metadataVersion(local.id)
            val localCount = documentStore.metadataPassphrase(local.id)
            val cloudOnly = documentStore.isContentStashed(local.id)
            val pinned = contentPolicy.policyFor(local.id) == LocalContentPolicy.PINNED

            if (cloudOnly && remote == null) {
                Tracing.e(Category.DRIVE_FILES, TAG, "reconcile: cloud-only doc=${local.id} has no remote copy")
                retryHandler.onFailure()
                onFailure("Remote copy of doc=${local.id} is missing")
                return
            }
            if (cloudOnly && remote != null && localVersion > remote.version) {
                val remotePages = remote.fileNames.toSet()
                val missing = local.pages.map { it.filename }.toSet() - remotePages
                if (missing.isNotEmpty()) {
                    Tracing.e(Category.DRIVE_FILES, TAG, "reconcile: cloud-only doc=${local.id} has missing remote pages")
                    retryHandler.onFailure()
                    onFailure("Remote copy of doc=${local.id} is incomplete")
                    return
                }
            }

            val action = when {
                remote == null -> "uploadNew"
                localVersion > remote.version -> "push"
                remote.version > localVersion -> "pull"
                currentCount > remote.passphrase -> "reEncrypt"
                cloudOnly && pinned -> "pull"
                else -> "noop"
            }
            // After a hard kill the provider can still report an interrupted
            // page as complete. Force a full page re-upload for the doc that
            // was being transferred instead of trusting those lengths. Keep
            // the recorded direction: an interrupted pull must still pull, and
            // an interrupted re-encrypt must upload with the new key/count.
            val effectiveAction = when {
                repairDocId == null || local.id != repairDocId -> action
                repairAction == "reEncrypt" -> "reEncrypt"
                (repairAction == "push" || repairAction == "uploadNew") &&
                    (action == "noop" || action == "push" || action == "uploadNew") &&
                    remote != null && !cloudOnly -> "push"
                else -> action
            }
            Tracing.d(Category.DRIVE_FILES, TAG, "reconcile: doc=${local.id} localV=$localVersion remoteV=${remote?.version} localC=$localCount remoteC=${remote?.passphrase} -> $effectiveAction")

            val phase = when (effectiveAction) {
                "pull" -> SyncPhase.DOWNLOADING
                "uploadNew", "push", "reEncrypt" -> SyncPhase.UPLOADING
                else -> SyncPhase.CHECKING
            }
            val verb = when (phase) {
                SyncPhase.UPLOADING -> "Uploading"
                SyncPhase.DOWNLOADING -> "Downloading"
                else -> "Checking"
            }
            progressTracker.beginDoc(phase, completedDocs, totalDocs, "$verb ${local.name}")
            if (effectiveAction != "noop") {
                syncSettings.setSyncInFlight(local.id, effectiveAction)
            }

            val ok = when (effectiveAction) {
                "uploadNew" -> try {
                    uploadEngine.uploadNewDocument(local.id)
                } catch (e: Exception) {
                    Tracing.e(Category.DRIVE_FILES, TAG, "reconcile: uploadNew threw for doc=${local.id}: ${e.message}")
                    false
                }
                "push" -> try {
                    uploadEngine.pushDocument(
                        local.id,
                        remote!!.passphrase,
                        forceAllPages = local.id == repairDocId,
                    )
                } catch (e: Exception) {
                    Tracing.e(Category.DRIVE_FILES, TAG, "reconcile: push threw for doc=${local.id}: ${e.message}")
                    false
                }
                "reEncrypt" -> try {
                    if (cloudOnly && !downloadEngine.pullDocument(remote!!, remoteCache)) {
                        false
                    } else {
                        val reEncrypted = uploadEngine.forceReEncryptDocument(local.id)
                        if (reEncrypted && cloudOnly) documentStore.stashContent(local.id)
                        reEncrypted
                    }
                } catch (e: Exception) {
                    Tracing.e(Category.DRIVE_FILES, TAG, "reconcile: reEncrypt threw for doc=${local.id}: ${e.message}")
                    false
                }
                "pull" -> try {
                    if (cloudOnly && !pinned) downloadEngine.pullMetadataOnly(remote!!)
                    else downloadEngine.pullDocument(remote!!, remoteCache)
                } catch (e: Exception) {
                    Tracing.e(Category.DRIVE_FILES, TAG, "reconcile: pull threw for doc=${local.id}: ${e.message}")
                    false
                }
                else -> true
            }
            if (!ok) {
                Tracing.e(Category.DRIVE_FILES, TAG, "reconcile: $effectiveAction failed for doc=${local.id}, aborting sync")
                retryHandler.onFailure()
                onFailure("$effectiveAction failed for doc=${local.id}")
                return
            }
            if (effectiveAction != "noop") {
                syncSettings.setSyncInFlight(null, null)
            }
            clearRepairIf(local.id)
            completedDocs++
            progressTracker.finishDoc(completedDocs, totalDocs)
        }

        for (remote in remoteDocs) {
            if (remote.isDeleted) continue
            if (remote.docId in excludeIds) continue
            val localExists = localDocs.any { it.id == remote.docId }
            if (localExists) continue
            if (remote.metadata == null) {
                Tracing.w(Category.DRIVE_FILES, TAG, "reconcile: remote-only doc=${remote.docId} has undecodable metadata, skipping")
                continue
            }
            Tracing.d(Category.DRIVE_FILES, TAG, "reconcile: remote-only doc=${remote.docId} v${remote.version} downloading")
            progressTracker.beginDoc(
                SyncPhase.DOWNLOADING,
                completedDocs,
                totalDocs,
                "Downloading ${remote.metadata.name}",
            )
            syncSettings.setSyncInFlight(remote.docId, "pull")
            val ok = try {
                downloadEngine.pullDocument(remote, remoteCache)
            } catch (e: Exception) {
                Tracing.e(Category.DRIVE_FILES, TAG, "reconcile: download threw for doc=${remote.docId}: ${e.message}")
                false
            }
            if (!ok) {
                Tracing.e(Category.DRIVE_FILES, TAG, "reconcile: download failed for doc=${remote.docId}, aborting sync")
                retryHandler.onFailure()
                onFailure("Download failed for doc=${remote.docId}")
                return
            }
            syncSettings.setSyncInFlight(null, null)
            clearRepairIf(remote.docId)
            completedDocs++
            progressTracker.finishDoc(completedDocs, totalDocs)
        }
        val repairId = repairDocId
        if (repairId != null &&
            localDocs.none { it.id == repairId } &&
            remoteDocs.none { it.docId == repairId }
        ) {
            // The document vanished while its repair was pending; nothing to fix.
            syncSettings.clearRepair()
            repairDocId = null
            repairAction = null
        }
        progressTracker.finishing(totalDocs)
    }

    private fun clearRepairIf(docId: String) {
        if (docId != repairDocId) return
        syncSettings.clearRepair()
        repairDocId = null
        repairAction = null
    }

    private suspend fun refreshSafCache() {
        val treeUri = localDriveIndex.getRootTreeUri()
        if (treeUri.isBlank()) return
        try {
            val resolver = context.contentResolver ?: return
            val uri = Uri.parse(treeUri)
            val docId = DocumentsContract.getTreeDocumentId(uri)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(uri, docId)
            resolver.refresh(docUri, null, null)
        } catch (e: Throwable) {
            Tracing.w(Category.DRIVE_FILES, TAG, "refreshSafCache: failed ${e.message}")
        }
    }

    companion object {
        private const val TAG = "SyncManager"
    }
}

private class SyncAborted : Exception()

// Renewal cadence for the mutex lease during a long sync (matches the token's
// stale-timeout budget in SyncMutex: 30s beats 180s by a wide margin).
private const val HEARTBEAT_INTERVAL_MS = 30_000L

/** Let the persisted folder/auth state settle before the automatic recovery sync. */
private const val RECOVERY_SYNC_DELAY_MS = 2_000L
