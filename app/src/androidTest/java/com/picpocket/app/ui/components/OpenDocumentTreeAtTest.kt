package com.picpocket.app.ui.components

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OpenDocumentTreeAtTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun aTreeUriIsPassedAsADocumentUri() {
        val tree = Uri.parse("content://com.example.documents/tree/primary%3AReceipts")

        val intent = OpenDocumentTreeAt().createIntent(context, tree)
        val initial = intent.getParcelableExtra<Uri>(DocumentsContract.EXTRA_INITIAL_URI)

        assertNotNull(initial)
        assertTrue(initial!!.pathSegments.contains("document"))
        assertEquals("primary:Receipts", DocumentsContract.getDocumentId(initial))
    }

    @Test
    fun anAlreadyDocumentUriIsUnchanged() {
        val document = Uri.parse("content://com.example.documents/document/primary%3AReceipts")

        val intent = OpenDocumentTreeAt().createIntent(context, document)

        assertEquals(
            document,
            intent.getParcelableExtra<Uri>(DocumentsContract.EXTRA_INITIAL_URI),
        )
    }

    @Test
    fun noFolderAddsNoInitialUri() {
        val intent = OpenDocumentTreeAt().createIntent(context, null)

        assertNull(intent.getParcelableExtra<Uri>(DocumentsContract.EXTRA_INITIAL_URI))
    }
}
