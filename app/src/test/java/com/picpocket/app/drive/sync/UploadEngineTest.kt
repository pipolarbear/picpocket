package com.picpocket.app.drive.sync

import com.picpocket.app.data.model.PageKind
import com.picpocket.app.data.store.DocumentStore
import com.picpocket.app.data.store.MetadataNaming
import com.picpocket.app.data.store.StoredDocument
import com.picpocket.app.data.store.StoredPage
import com.picpocket.app.util.MainCoroutineRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
@ExperimentalCoroutinesApi
class UploadEngineTest {

    @get:Rule
    val coroutineRule = MainCoroutineRule()

    private val driveFileManager = mockk<DriveFileManager>()
    private val documentStore = mockk<DocumentStore>()
    private val localDriveIndex = mockk<LocalDriveIndex>()
    private val encryptionManager = mockk<com.picpocket.app.drive.EncryptionManager>(relaxed = true)

    /** The provider's view of the doc folder during the test. */
    private val remoteFiles = mutableMapOf<String, Long>()

    private lateinit var uploadEngine: UploadEngine

    @Before
    fun setUp() {
        remoteFiles.clear()
        every { localDriveIndex.getRootTreeUri() } returns "content://tree/"
        every { localDriveIndex.passphraseCount } returns 1
        every { encryptionManager.uploadedSize(any()) } returns 3L
        coEvery { driveFileManager.createDocFolder(any(), any()) } returns true
        coEvery { driveFileManager.listFileLengths(any(), any()) } answers { remoteFiles.toMap() }
        coEvery { driveFileManager.listFileNames(any(), any()) } answers { remoteFiles.keys.toList() }
        coEvery { driveFileManager.deleteFileByName(any(), any(), any()) } answers {
            remoteFiles.remove(invocation.args[2] as String)
            true
        }
        coEvery { driveFileManager.deleteDocFolder(any(), any()) } answers {
            remoteFiles.clear()
            true
        }
        coEvery { driveFileManager.writeFile(any(), any(), any(), any()) } answers {
            val name = invocation.args[2] as String
            val data = invocation.args[3] as ByteArray
            remoteFiles[name] = if (MetadataNaming.isMetadata(name)) data.size.toLong() else 3L
            WriteOutcome.Verified
        }
        uploadEngine = UploadEngine(
            driveFileManager,
            documentStore,
            localDriveIndex,
            encryptionManager,
            SyncProgressTracker(),
        )
    }

    private fun doc(id: String, pages: List<StoredPage>): StoredDocument =
        StoredDocument(id = id, name = "Doc", createdAt = 0L, updatedAt = 0L, pages = pages.toMutableList())

    private fun tempPage(): File {
        val f = File.createTempFile("test", ".jpg")
        f.writeBytes(byteArrayOf(1, 2, 3))
        return f
    }

    @Test
    fun `uploadNewDocument returns false when page write fails`() = runTest {
        val d = doc("doc-1", listOf(StoredPage(pageNumber = 1, filename = "abc123.jpg", createdAt = 0L)))
        coEvery { documentStore.readMetadata("doc-1") } returns Result.success(d)
        coEvery { documentStore.metadataVersion("doc-1") } returns 0
        every { documentStore.pageFile("doc-1", "abc123.jpg") } returns tempPage()
        coEvery { driveFileManager.writeFile(any(), any(), any(), any()) } returns WriteOutcome.Failed("boom")

        val result = uploadEngine.uploadNewDocument("doc-1")

        assertFalse(result)
    }

    @Test
    fun `uploadNewDocument returns false when metadata write fails`() = runTest {
        val d = doc("doc-1", emptyList())
        coEvery { documentStore.readMetadata("doc-1") } returns Result.success(d)
        coEvery { documentStore.metadataVersion("doc-1") } returns 0
        coEvery { driveFileManager.writeFile(any(), any(), eq(MetadataNaming.name(0, 1)), any()) } returns WriteOutcome.Failed("meta boom")

        val result = uploadEngine.uploadNewDocument("doc-1")

        assertFalse(result)
    }

    @Test
    fun `uploadNewDocument verifies pages, writes renamed metadata and records local version`() = runTest {
        val d = doc("doc-1", listOf(StoredPage(pageNumber = 1, filename = "abc123.jpg", createdAt = 0L)))
        coEvery { documentStore.readMetadata("doc-1") } returns Result.success(d)
        coEvery { documentStore.metadataVersion("doc-1") } returns 0
        every { documentStore.pageFile("doc-1", "abc123.jpg") } returns tempPage()
        coEvery { documentStore.writeMetadataAt("doc-1", d, 0, 1) } returns Result.success(Unit)

        val result = uploadEngine.uploadNewDocument("doc-1")

        assertTrue(result)
        coVerify { driveFileManager.writeFile(any(), any(), eq("abc123.jpg"), any()) }
        coVerify { driveFileManager.writeFile(any(), any(), eq(MetadataNaming.name(0, 1)), any()) }
        coVerify { documentStore.writeMetadataAt("doc-1", d, 0, 1) }
    }

    @Test
    fun `uploadNewDocument repairs a zero-byte page left by a previous attempt`() = runTest {
        val d = doc("doc-1", listOf(StoredPage(pageNumber = 1, filename = "abc123.jpg", createdAt = 0L)))
        coEvery { documentStore.readMetadata("doc-1") } returns Result.success(d)
        coEvery { documentStore.metadataVersion("doc-1") } returns 0
        every { documentStore.pageFile("doc-1", "abc123.jpg") } returns tempPage()
        coEvery { documentStore.writeMetadataAt("doc-1", d, 0, 1) } returns Result.success(Unit)
        remoteFiles["abc123.jpg"] = 0L

        val result = uploadEngine.uploadNewDocument("doc-1")

        assertTrue(result)
        assertTrue((remoteFiles["abc123.jpg"] ?: 0L) > 0L)
        coVerify { driveFileManager.writeFile(any(), any(), eq("abc123.jpg"), any()) }
    }

    @Test
    fun `uploadNewDocument fails instead of uploading an empty local page`() = runTest {
        val d = doc("doc-1", listOf(StoredPage(pageNumber = 1, filename = "abc123.jpg", createdAt = 0L)))
        coEvery { documentStore.readMetadata("doc-1") } returns Result.success(d)
        coEvery { documentStore.metadataVersion("doc-1") } returns 0
        val empty = File.createTempFile("test", ".jpg")
        every { documentStore.pageFile("doc-1", "abc123.jpg") } returns empty

        val result = uploadEngine.uploadNewDocument("doc-1")

        assertFalse(result)
    }

    @Test
    fun `pushDocument uploads missing pages and deletes unreferenced remote pages`() = runTest {
        val d = doc("doc-1", listOf(StoredPage(pageNumber = 1, filename = "abc123.jpg", createdAt = 0L)))
        coEvery { documentStore.readMetadata("doc-1") } returns Result.success(d)
        coEvery { documentStore.metadataVersion("doc-1") } returns 4
        every { documentStore.pageFile("doc-1", "abc123.jpg") } returns tempPage()
        coEvery { documentStore.writeMetadataAt("doc-1", d, 4, 1) } returns Result.success(Unit)
        remoteFiles["stale.jpg"] = 1L
        remoteFiles[MetadataNaming.name(3, 1)] = 1L

        val result = uploadEngine.pushDocument("doc-1", 1)

        assertTrue(result)
        coVerify { driveFileManager.writeFile(any(), any(), eq("abc123.jpg"), any()) }
        coVerify { driveFileManager.deleteFileByName("content://tree/", "doc-1", "stale.jpg") }
        coVerify { driveFileManager.deleteFileByName("content://tree/", "doc-1", MetadataNaming.name(3, 1)) }
        coVerify { documentStore.writeMetadataAt("doc-1", d, 4, 1) }
    }

    @Test
    fun `pushDocument forceAllPages repairs a page whose remote length looks right`() = runTest {
        val d = doc(
            "doc-1",
            listOf(
                StoredPage(
                    pageNumber = 1,
                    filename = "abc123.jpg",
                    fileSizeBytes = 3,
                    createdAt = 0L,
                ),
            ),
        )
        coEvery { documentStore.readMetadata("doc-1") } returns Result.success(d)
        coEvery { documentStore.metadataVersion("doc-1") } returns 4
        every { documentStore.pageFile("doc-1", "abc123.jpg") } returns tempPage()
        coEvery { documentStore.writeMetadataAt("doc-1", d, 4, 1) } returns Result.success(Unit)
        remoteFiles["abc123.jpg"] = 3L

        val result = uploadEngine.pushDocument("doc-1", 1, forceAllPages = true)

        assertTrue(result)
        coVerify { driveFileManager.writeFile(any(), any(), eq("abc123.jpg"), any()) }
    }

    @Test
    fun `forceReEncryptDocument re-uploads every page under current count`() = runTest {
        val d = doc("doc-1", listOf(StoredPage(pageNumber = 1, filename = "abc123.jpg", createdAt = 0L)))
        coEvery { documentStore.readMetadata("doc-1") } returns Result.success(d)
        coEvery { documentStore.metadataVersion("doc-1") } returns 2
        every { documentStore.pageFile("doc-1", "abc123.jpg") } returns tempPage()
        coEvery { documentStore.writeMetadataAt("doc-1", d, 2, 1) } returns Result.success(Unit)
        remoteFiles["abc123.jpg"] = 3L
        remoteFiles[MetadataNaming.name(2, 0)] = 1L

        val result = uploadEngine.forceReEncryptDocument("doc-1")

        assertTrue(result)
        coVerify { driveFileManager.writeFile(any(), any(), eq("abc123.jpg"), any()) }
        coVerify { driveFileManager.deleteFileByName(any(), any(), eq(MetadataNaming.name(2, 0))) }
        coVerify { documentStore.writeMetadataAt("doc-1", d, 2, 1) }
    }

    @Test
    fun `uploadNewDocument uploads a shared native pdf source once`() = runTest {
        val d = doc(
            "doc-1",
            listOf(
                StoredPage(pageNumber = 1, filename = "source.pdf", createdAt = 0L, kind = PageKind.PDF, pdfPageIndex = 0),
                StoredPage(pageNumber = 2, filename = "source.pdf", createdAt = 0L, kind = PageKind.PDF, pdfPageIndex = 1),
            ),
        )
        coEvery { documentStore.readMetadata("doc-1") } returns Result.success(d)
        coEvery { documentStore.metadataVersion("doc-1") } returns 0
        every { documentStore.pageFile("doc-1", "source.pdf") } returns tempPage()
        coEvery { documentStore.writeMetadataAt("doc-1", d, 0, 1) } returns Result.success(Unit)

        val result = uploadEngine.uploadNewDocument("doc-1")

        assertTrue(result)
        coVerify(exactly = 1) { driveFileManager.writeFile(any(), any(), eq("source.pdf"), any()) }
    }
}
