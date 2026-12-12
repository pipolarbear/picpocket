package com.picpocket.app.data.workflow

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.picpocket.app.MainActivity
import com.picpocket.app.domain.workflow.model.FolderAccessFix
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Makes workflow outcomes visible outside the editor: a run that failed or is
 * waiting for a network must not disappear silently.
 */
@Singleton
class WorkflowRunNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    fun notifyDeferred(workflowName: String, documentName: String?) =
        post(
            DEFERRED_ID,
            "Workflow waiting",
            "${describe(workflowName, documentName)} is waiting for network",
            fix = null,
        )

    fun notifyAwaitingForeground(workflowName: String, documentName: String?) =
        post(
            DEFERRED_ID,
            "Workflow waiting",
            "Open PicPocket to finish ${describe(workflowName, documentName)}",
            fix = null,
        )

    fun notifyFailed(
        workflowName: String,
        documentName: String?,
        reason: String?,
        fix: FolderAccessFix? = null,
    ) = post(
        FAILED_ID,
        "Workflow failed",
        "${describe(workflowName, documentName)}: ${reason ?: "unknown error"}" +
            if (fix != null) " Tap to grant access." else "",
        fix,
    )

    /** Removes the "waiting" notification once nothing is left in the queue. */
    fun clearDeferred() {
        runCatching { NotificationManagerCompat.from(context).cancel(DEFERRED_ID) }
    }

    /** Removes a failure notification once its folder access was restored. */
    fun clearFailed() {
        runCatching { NotificationManagerCompat.from(context).cancel(FAILED_ID) }
    }

    private fun describe(workflowName: String, documentName: String?): String =
        if (documentName.isNullOrBlank()) {
            "\"$workflowName\""
        } else {
            "\"$workflowName\" on \"$documentName\""
        }

    /**
     * Tapping a folder-access failure goes straight to the repair flow; other
     * notifications just bring PicPocket to the front.
     */
    private fun contentIntent(fix: FolderAccessFix?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (fix != null) FolderAccessFixIntent.put(this, fix)
        }
        return PendingIntent.getActivity(
            context,
            if (fix != null) FIX_REQUEST_CODE else OPEN_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun post(id: Int, title: String, text: String, fix: FolderAccessFix?) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Workflows", NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent(fix))
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(id, notification) }
    }

    private companion object {
        const val CHANNEL_ID = "workflow"
        const val DEFERRED_ID = 1002
        const val FAILED_ID = 1003
        const val FIX_REQUEST_CODE = 2001
        const val OPEN_REQUEST_CODE = 2002
    }
}
