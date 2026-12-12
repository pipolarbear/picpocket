package com.picpocket.app.drive.sync

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SyncSettings @Inject constructor(
    @ApplicationContext context: Context,
) {
    // Config survives test resets; the attempt/outcome journal is deliberately
    // separate so a force-stopped test cannot report an interrupted sync in the
    // next test.
    private val configPrefs = context.getSharedPreferences("sync_settings", 0)
    private val statusPrefs = context.getSharedPreferences("sync_status", 0)

    var syncEnabled: Boolean
        get() = configPrefs.getBoolean(KEY_SYNC_ENABLED, false)
        set(value) = configPrefs.edit().putBoolean(KEY_SYNC_ENABLED, value).apply()

    var syncIntervalHours: Int
        get() = configPrefs.getInt(KEY_SYNC_INTERVAL, 1)
        set(value) = configPrefs.edit().putInt(KEY_SYNC_INTERVAL, value).apply()

    /** Days to keep AUTO documents locally; 0 disables age-based eviction. */
    var localRetentionDays: Int
        get() = configPrefs.getInt(KEY_LOCAL_RETENTION_DAYS, 0)
        set(value) = configPrefs.edit()
            .putInt(KEY_LOCAL_RETENTION_DAYS, value.coerceAtLeast(0)).apply()

    /** Epoch millis of the last fully successful sync; 0 when never synced. */
    var lastSyncedAt: Long
        get() = statusPrefs.getLong(KEY_LAST_SYNCED_AT, 0L)
        set(value) = statusPrefs.edit().putLong(KEY_LAST_SYNCED_AT, value).apply()

    /** True between the start of a sync attempt and its terminal outcome. */
    val syncAttemptInProgress: Boolean
        get() = statusPrefs.getBoolean(KEY_ATTEMPT_IN_PROGRESS, false)

    /** Epoch millis when the most recent attempt started; 0 when never run. */
    val lastSyncAttemptAt: Long
        get() = statusPrefs.getLong(KEY_LAST_ATTEMPT_AT, 0L)

    val lastSyncOutcome: SyncOutcome
        get() = statusPrefs.getString(KEY_LAST_OUTCOME, null)
            ?.let { runCatching { SyncOutcome.valueOf(it) }.getOrNull() }
            ?: SyncOutcome.NEVER

    /** User-facing reason for the last failed/skipped/interrupted attempt. */
    val lastSyncReason: String?
        get() = statusPrefs.getString(KEY_LAST_REASON, null)

    /**
     * Doc whose page transfer was in flight when the process stopped. Used to
     * force a full page re-upload on recovery instead of trusting the provider's
     * stale "file exists and has the right length" view.
     */
    val syncInFlightDocId: String?
        get() = statusPrefs.getString(KEY_IN_FLIGHT_DOC, null)

    /** Action ("push", "pull", ...) in flight for [syncInFlightDocId]. */
    val syncInFlightAction: String?
        get() = statusPrefs.getString(KEY_IN_FLIGHT_ACTION, null)

    fun setSyncInFlight(docId: String?, action: String?) {
        // commit(): the journal must survive a force-stop immediately after it
        // is written, unlike ordinary preference updates.
        statusPrefs.edit()
            .putString(KEY_IN_FLIGHT_DOC, docId)
            .putString(KEY_IN_FLIGHT_ACTION, action)
            .commit()
    }

    /**
     * The document whose interrupted transfer still needs a forced page
     * repair. Kept until the repair upload has been verified so another
     * process death cannot lose it.
     */
    val repairDocId: String?
        get() = statusPrefs.getString(KEY_REPAIR_DOC, null)

    val repairAction: String?
        get() = statusPrefs.getString(KEY_REPAIR_ACTION, null)

    fun setRepair(docId: String?, action: String?) {
        statusPrefs.edit()
            .putString(KEY_REPAIR_DOC, docId)
            .putString(KEY_REPAIR_ACTION, action)
            .commit()
    }

    fun clearRepair() = setRepair(null, null)

    /**
     * Marks an attempt as running. If the process dies before [finishSyncAttempt]
     * the flag stays set and the next launch reports an interrupted sync.
     */
    fun beginSyncAttempt() {
        // commit(): the status must be immediately visible to the harness and
        // must survive a force-stop right after the attempt starts.
        statusPrefs.edit()
            .putBoolean(KEY_ATTEMPT_IN_PROGRESS, true)
            .putLong(KEY_LAST_ATTEMPT_AT, System.currentTimeMillis())
            .putString(KEY_LAST_OUTCOME, SyncOutcome.RUNNING.name)
            .remove(KEY_LAST_REASON)
            .commit()
    }

    fun finishSyncAttempt(outcome: SyncOutcome, reason: String? = null) {
        val editor = statusPrefs.edit()
            .putBoolean(KEY_ATTEMPT_IN_PROGRESS, false)
            .putString(KEY_LAST_OUTCOME, outcome.name)
        if (reason.isNullOrBlank()) {
            editor.remove(KEY_LAST_REASON)
        } else {
            editor.putString(KEY_LAST_REASON, reason)
        }
        if (outcome == SyncOutcome.COMPLETED) {
            editor.putLong(KEY_LAST_SYNCED_AT, System.currentTimeMillis())
        }
        editor.commit()
    }

    companion object {
        private const val KEY_SYNC_ENABLED = "sync_enabled"
        private const val KEY_SYNC_INTERVAL = "sync_interval_hours"
        private const val KEY_LOCAL_RETENTION_DAYS = "local_retention_days"
        private const val KEY_LAST_SYNCED_AT = "last_synced_at"
        private const val KEY_ATTEMPT_IN_PROGRESS = "sync_attempt_in_progress"
        private const val KEY_LAST_ATTEMPT_AT = "last_sync_attempt_at"
        private const val KEY_LAST_OUTCOME = "last_sync_outcome"
        private const val KEY_LAST_REASON = "last_sync_reason"
        private const val KEY_IN_FLIGHT_DOC = "sync_in_flight_doc"
        private const val KEY_IN_FLIGHT_ACTION = "sync_in_flight_action"
        private const val KEY_REPAIR_DOC = "sync_repair_doc"
        private const val KEY_REPAIR_ACTION = "sync_repair_action"
    }
}
