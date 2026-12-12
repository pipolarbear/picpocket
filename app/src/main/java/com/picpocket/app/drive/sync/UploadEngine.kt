package com.picpocket.app.drive.sync

import com.picpocket.app.data.store.DocumentStore
import com.picpocket.app.data.store.MetadataNaming
import com.picpocket.app.data.store.StoredDocument
import com.picpocket.app.debug.Category
import com.picpocket.app.debug.Tracing
import com.picpocket.app.drive.EncryptionManager

import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class UploadEngine @Inject constructor(
    private val driveFileManager: DriveFileManager,
    private val documentStore: DocumentStore,
    private val localDriveIndex: LocalDriveIndex,
    private val encryptionManager: EncryptionManager,
    private val progressTracker: SyncProgressTracker,
) {
    private val json = Json { prettyPrint = true }

    private fun treeUri(): String? {
        val uri = localDriveIndex.getRootTreeUri()
        return uri.ifBlank { null }
    }

    private suspend fun cleanupOldMetadata(tree: String, docId: String, newName: String) {
        for (name in driveFileManager.listFileNames(tree, docId)) {
            if (name != newName && MetadataNaming.isMetadata(name)) {
                driveFileManager.deleteFileByName(tree, docId, name)
            }
        }
    }

    suspend fun ensureFolder(docId: String): Boolean {
        val tree = treeUri() ?: return false
        return driveFileManager.createDocFolder(tree, docId)
    }

    suspend fun uploadNewDocument(docId: String): Boolean {
        val tree = treeUri() ?: return false
        val doc = documentStore.readMetadata(docId).getOrNull() ?: return false
        if (!ensureFolder(docId)) return false
        val version = documentStore.metadataVersion(docId)
        val passphrase = localDriveIndex.passphraseCount
        val pages = doc.pages.distinctBy { it.filename }

        val expected = expectedPageSizes(docId, doc) ?: return false
        pages.forEachIndexed { index, page ->
            val pageFile = documentStore.pageFile(docId, page.filename)
            if (!pageFile.exists() || pageFile.length() <= 0L) {
                Tracing.w(Category.DRIVE_FILES, TAG, "uploadNewDocument: local page ${page.filename} is missing or empty")
                cleanupNewDoc(tree, docId)
                return false
            }
            val outcome = driveFileManager.writeFile(tree, docId, page.filename, pageFile.readBytes())
            if (outcome !is WriteOutcome.Verified) {
                Tracing.w(Category.DRIVE_FILES, TAG, "uploadNewDocument: page ${page.filename} failed: ${(outcome as? WriteOutcome.Failed)?.reason}")
                cleanupNewDoc(tree, docId)
                return false
            }
            progressTracker.page(index + 1, pages.size)
        }

        if (!convergeDocumentFolder(tree, docId, expected, deleteExtras = true)) {
            cleanupNewDoc(tree, docId)
            return false
        }

        val metadataBytes = json.encodeToString(doc).toByteArray(Charsets.UTF_8)
        val metaName = MetadataNaming.name(version, passphrase)
        val metaOutcome = driveFileManager.writeFile(tree, docId, metaName, metadataBytes)
        if (metaOutcome !is WriteOutcome.Verified) {
            Tracing.w(Category.DRIVE_FILES, TAG, "uploadNewDocument: metadata failed for $docId: ${(metaOutcome as? WriteOutcome.Failed)?.reason}")
            cleanupNewDoc(tree, docId)
            return false
        }

        cleanupOldMetadata(tree, docId, metaName)
        documentStore.writeMetadataAt(docId, doc, version, passphrase)
        return true
    }

    suspend fun pushDocument(
        docId: String,
        remotePassphrase: Int,
        forceAllPages: Boolean = false,
    ): Boolean {
        val tree = treeUri() ?: return false
        val doc = documentStore.readMetadata(docId).getOrNull() ?: return false
        if (!ensureFolder(docId)) return false
        val version = documentStore.metadataVersion(docId)

        // A file name is not proof that its contents completed: an interrupted
        // upload can leave 0-byte or partial remote pages. Compare the remote
        // length against the expected stored size and re-upload mismatches.
        val remoteLengths = driveFileManager.listFileLengths(tree, docId)
        val expected = expectedPageSizes(docId, doc) ?: return false
        val pages = doc.pages.distinctBy { it.filename }

        val toUpload = if (forceAllPages) {
            // Recovery path: the provider can claim an interrupted page is
            // complete even when the server still has a short/0-byte file.
            pages.filter { expected.containsKey(it.filename) }
        } else {
            pages.filter { page -> remoteLengths[page.filename] != expected[page.filename] }
        }
        toUpload.forEachIndexed { index, page ->
            val pageFile = documentStore.pageFile(docId, page.filename)
            if (!pageFile.exists() || pageFile.length() <= 0L) {
                Tracing.w(Category.DRIVE_FILES, TAG, "pushDocument: local page ${page.filename} is missing or empty")
                cleanupNewRemoteFiles(tree, docId, remoteLengths.keys)
                return false
            }
            val outcome = driveFileManager.writeFile(tree, docId, page.filename, pageFile.readBytes())
            if (outcome !is WriteOutcome.Verified) {
                Tracing.w(Category.DRIVE_FILES, TAG, "pushDocument: page ${page.filename} failed: ${(outcome as? WriteOutcome.Failed)?.reason}")
                cleanupNewRemoteFiles(tree, docId, remoteLengths.keys)
                return false
            }
            progressTracker.page(index + 1, toUpload.size)
        }

        // Verify the whole page set before committing metadata. For an
        // existing doc, extras are left until the new metadata is committed so
        // a failure cannot break the last good version.
        if (!convergeDocumentFolder(tree, docId, expected, deleteExtras = false)) {
            cleanupNewRemoteFiles(tree, docId, remoteLengths.keys)
            return false
        }

        val metadataBytes = json.encodeToString(doc).toByteArray(Charsets.UTF_8)
        val metaName = MetadataNaming.name(version, remotePassphrase)
        val metaOutcome = driveFileManager.writeFile(tree, docId, metaName, metadataBytes)
        if (metaOutcome !is WriteOutcome.Verified) {
            Tracing.w(Category.DRIVE_FILES, TAG, "pushDocument: metadata failed for $docId: ${(metaOutcome as? WriteOutcome.Failed)?.reason}")
            cleanupNewRemoteFiles(tree, docId, remoteLengths.keys)
            return false
        }

        cleanupOldMetadata(tree, docId, metaName)
        cleanupCommittedExtras(tree, docId, expected.keys)
        documentStore.writeMetadataAt(docId, doc, version, remotePassphrase)
        return true
    }

    suspend fun forceReEncryptDocument(docId: String): Boolean {
        val tree = treeUri() ?: return false
        val doc = documentStore.readMetadata(docId).getOrNull() ?: return false
        if (!ensureFolder(docId)) return false
        val version = documentStore.metadataVersion(docId)
        val passphrase = localDriveIndex.passphraseCount
        val pages = doc.pages.distinctBy { it.filename }
        val remoteLengths = driveFileManager.listFileLengths(tree, docId)
        val expected = expectedPageSizes(docId, doc) ?: return false

        pages.forEachIndexed { index, page ->
            val pageFile = documentStore.pageFile(docId, page.filename)
            if (!pageFile.exists() || pageFile.length() <= 0L) {
                Tracing.w(Category.DRIVE_FILES, TAG, "forceReEncryptDocument: local page ${page.filename} is missing or empty")
                cleanupNewRemoteFiles(tree, docId, remoteLengths.keys)
                return false
            }
            val outcome = driveFileManager.writeFile(tree, docId, page.filename, pageFile.readBytes())
            if (outcome !is WriteOutcome.Verified) {
                Tracing.w(Category.DRIVE_FILES, TAG, "forceReEncryptDocument: page ${page.filename} failed: ${(outcome as? WriteOutcome.Failed)?.reason}")
                cleanupNewRemoteFiles(tree, docId, remoteLengths.keys)
                return false
            }
            progressTracker.page(index + 1, pages.size)
        }

        if (!convergeDocumentFolder(tree, docId, expected, deleteExtras = false)) {
            cleanupNewRemoteFiles(tree, docId, remoteLengths.keys)
            return false
        }

        val metadataBytes = json.encodeToString(doc).toByteArray(Charsets.UTF_8)
        val metaName = MetadataNaming.name(version, passphrase)
        val metaOutcome = driveFileManager.writeFile(tree, docId, metaName, metadataBytes)
        if (metaOutcome !is WriteOutcome.Verified) {
            Tracing.w(Category.DRIVE_FILES, TAG, "forceReEncryptDocument: metadata failed for $docId: ${(metaOutcome as? WriteOutcome.Failed)?.reason}")
            cleanupNewRemoteFiles(tree, docId, remoteLengths.keys)
            return false
        }

        cleanupOldMetadata(tree, docId, metaName)
        cleanupCommittedExtras(tree, docId, expected.keys)
        documentStore.writeMetadataAt(docId, doc, version, passphrase)
        return true
    }

    /** Every page must have a non-empty local file; the metadata size is the expected remote size. */
    private fun expectedPageSizes(docId: String, doc: StoredDocument): Map<String, Long>? {
        val sizes = linkedMapOf<String, Long>()
        for (page in doc.pages.distinctBy { it.filename }) {
            val pageFile = documentStore.pageFile(docId, page.filename)
            if (!pageFile.exists()) {
                Tracing.w(Category.DRIVE_FILES, TAG, "expectedPageSizes: missing local page ${page.filename} for $docId")
                return null
            }
            val localSize = pageFile.length()
            if (localSize <= 0L) {
                Tracing.w(Category.DRIVE_FILES, TAG, "expectedPageSizes: empty local page ${page.filename} for $docId")
                return null
            }
            sizes[page.filename] = encryptionManager.uploadedSize(localSize)
        }
        return sizes
    }

    /**
     * Waits until the provider's view of the doc folder contains every expected
     * page at the expected size. This is the barrier before the metadata commit:
     * an interrupted SAF write can leave a 0-byte or missing page, and the
     * provider listing can lag behind the write.
     */
    private suspend fun convergeDocumentFolder(
        tree: String,
        docId: String,
        expected: Map<String, Long>,
        deleteExtras: Boolean,
    ): Boolean {
        for (attempt in 1..FOLDER_VERIFY_ATTEMPTS) {
            val remote = driveFileManager.listFileLengths(tree, docId)
            val missing = expected.filter { (name, size) -> remote[name] != size }
            val extras = remote.keys.filter { name ->
                name !in expected && !MetadataNaming.isMetadata(name) && name != DELETED_TOMBSTONE
            }
            if (missing.isEmpty() && (!deleteExtras || extras.isEmpty())) return true
            if (attempt == FOLDER_VERIFY_ATTEMPTS) {
                Tracing.w(
                    Category.DRIVE_FILES, TAG,
                    "converge: $docId not clean after $attempt attempts " +
                        "(missing=${missing.keys}, extras=$extras)",
                )
                return false
            }
            for (name in missing.keys) {
                val pageFile = documentStore.pageFile(docId, name)
                if (!pageFile.exists() || pageFile.length() <= 0L) {
                    Tracing.w(Category.DRIVE_FILES, TAG, "converge: local page $name disappeared for $docId")
                    return false
                }
                val outcome = driveFileManager.writeFile(tree, docId, name, pageFile.readBytes())
                if (outcome !is WriteOutcome.Verified) {
                    Tracing.w(Category.DRIVE_FILES, TAG, "converge: page $name failed for $docId: ${(outcome as? WriteOutcome.Failed)?.reason}")
                    return false
                }
            }
            if (deleteExtras) {
                for (name in extras) {
                    if (!driveFileManager.deleteFileByName(tree, docId, name)) {
                        Tracing.w(Category.DRIVE_FILES, TAG, "converge: could not delete extra $name for $docId")
                    }
                }
            }
            delay(FOLDER_VERIFY_DELAY_MS)
        }
        return false
    }

    /** A failed first upload must not leave a half-document on the server. */
    private suspend fun cleanupNewDoc(tree: String, docId: String) {
        val names = driveFileManager.listFileNames(tree, docId)
        if (names.any { MetadataNaming.isMetadata(it) }) {
            Tracing.w(Category.DRIVE_FILES, TAG, "cleanupNewDoc: keeping $docId because a metadata file exists")
            return
        }
        driveFileManager.deleteDocFolder(tree, docId)
    }

    /**
     * Removes only files created by a failed attempt. Old pages and the old
     * metadata remain so the last committed version is unchanged.
     */
    private suspend fun cleanupNewRemoteFiles(tree: String, docId: String, before: Set<String>) {
        for (name in driveFileManager.listFileNames(tree, docId) - before) {
            if (MetadataNaming.isMetadata(name) || name == DELETED_TOMBSTONE) continue
            driveFileManager.deleteFileByName(tree, docId, name)
        }
    }

    /** After the new metadata is committed, old page files can be removed. */
    private suspend fun cleanupCommittedExtras(tree: String, docId: String, expected: Set<String>) {
        for (name in driveFileManager.listFileNames(tree, docId)) {
            if (name in expected || MetadataNaming.isMetadata(name) || name == DELETED_TOMBSTONE) continue
            driveFileManager.deleteFileByName(tree, docId, name)
        }
    }

    suspend fun uploadDeletedTombstone(docId: String, deviceId: String) {
        val tree = treeUri() ?: return

        val tombstoneData = json.encodeToString(
            TombstoneData(deletedAt = System.currentTimeMillis(), byDevice = deviceId, acknowledgedBy = listOf(deviceId))
        ).toByteArray(Charsets.UTF_8)

        driveFileManager.writeFile(tree, docId, ".deleted", tombstoneData)
    }

    companion object {
        private const val TAG = "UploadEngine"
        private const val DELETED_TOMBSTONE = ".deleted"
        private const val FOLDER_VERIFY_ATTEMPTS = 5
        private const val FOLDER_VERIFY_DELAY_MS = 2_000L
    }
}

@Serializable
data class TombstoneData(
    val deletedAt: Long,
    val byDevice: String,
    val acknowledgedBy: List<String>,
)
