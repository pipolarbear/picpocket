package com.picpocket.app.data.workflow

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.picpocket.app.MainActivity
import com.picpocket.app.domain.workflow.model.FolderAccessFix
import com.picpocket.app.domain.workflow.model.TriggerEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class WorkflowRunNotifierTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val notifier = WorkflowRunNotifier(app)

    private fun lastNotification() =
        Shadows.shadowOf(app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .allNotifications
            .last()

    @Test
    fun `a fixable failure opens the repair request on tap`() {
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val fix = FolderAccessFix(
            workflowId = 7L,
            workflowName = "Receipts",
            nodeId = "save",
            folderUri = "content://com.example.documents/tree/primary%3AReceipts",
            folderName = "Receipts",
            documentId = "doc-1",
            documentName = "Receipt",
            trigger = TriggerEvent.TAGGED,
        )

        notifier.notifyFailed("Receipts", "Receipt", "folder access was revoked", fix)

        val notification = lastNotification()
        assertTrue(notification.actions.isNullOrEmpty())
        val intent = Shadows.shadowOf(notification.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        assertEquals(fix, FolderAccessFixIntent.read(intent))
        assertTrue(notification.extras.getCharSequence("android.text").toString().contains("Tap to grant access"))
    }

    @Test
    fun `an unrelated failure opens the app without a repair`() {
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

        notifier.notifyFailed("Receipts", "Receipt", "the document could not be rendered", null)

        val notification = lastNotification()
        assertTrue(notification.actions.isNullOrEmpty())
        val intent = Shadows.shadowOf(notification.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, intent.component?.className)
        assertNull(FolderAccessFixIntent.read(intent))
        assertTrue(
            !notification.extras.getCharSequence("android.text").toString().contains("Tap to grant access"),
        )
    }
}
