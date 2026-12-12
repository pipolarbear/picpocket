package com.picpocket.app.drive.sync

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncSettingsTest {

    private lateinit var settings: SyncSettings

    @Before
    fun setUp() {
        settings = SyncSettings(ApplicationProvider.getApplicationContext())
    }

    @Test
    fun `syncEnabled defaults to false`() {
        assertFalse(settings.syncEnabled)
    }

    @Test
    fun `set syncEnabled to false`() {
        settings.syncEnabled = false
        assertFalse(settings.syncEnabled)
    }

    @Test
    fun `set syncEnabled to true`() {
        settings.syncEnabled = false
        settings.syncEnabled = true
        assertTrue(settings.syncEnabled)
    }

    @Test
    fun `syncIntervalHours defaults to 1`() {
        assertEquals(1, settings.syncIntervalHours)
    }

    @Test
    fun `set syncIntervalHours`() {
        settings.syncIntervalHours = 4
        assertEquals(4, settings.syncIntervalHours)
    }

    @Test
    fun `interrupted attempt keeps its marker until reported`() {
        settings.beginSyncAttempt()
        assertTrue(settings.syncAttemptInProgress)
        assertEquals(SyncOutcome.RUNNING, settings.lastSyncOutcome)
        assertTrue(settings.lastSyncAttemptAt > 0L)

        settings.finishSyncAttempt(SyncOutcome.INTERRUPTED, "The app stopped")
        assertFalse(settings.syncAttemptInProgress)
        assertEquals(SyncOutcome.INTERRUPTED, settings.lastSyncOutcome)
        assertEquals("The app stopped", settings.lastSyncReason)
    }

    @Test
    fun `completed attempt updates last synced time`() {
        val previous = settings.lastSyncedAt
        settings.beginSyncAttempt()
        settings.finishSyncAttempt(SyncOutcome.COMPLETED)
        assertFalse(settings.syncAttemptInProgress)
        assertEquals(SyncOutcome.COMPLETED, settings.lastSyncOutcome)
        assertTrue(settings.lastSyncedAt >= previous)
        assertTrue(settings.lastSyncedAt > 0L)
    }

    @Test
    fun `skipped attempt keeps a user-facing reason`() {
        settings.beginSyncAttempt()
        settings.finishSyncAttempt(SyncOutcome.SKIPPED, "No network connection")
        assertEquals(SyncOutcome.SKIPPED, settings.lastSyncOutcome)
        assertEquals("No network connection", settings.lastSyncReason)
    }

    @Test
    fun `in-flight journal keeps doc and direction`() {
        settings.setSyncInFlight("doc-1", "push")
        assertEquals("doc-1", settings.syncInFlightDocId)
        assertEquals("push", settings.syncInFlightAction)
        settings.setSyncInFlight(null, null)
        assertNull(settings.syncInFlightDocId)
        assertNull(settings.syncInFlightAction)
    }

    @Test
    fun `repair marker persists independently of the in-flight journal`() {
        settings.setRepair("doc-1", "push")
        settings.setSyncInFlight(null, null)

        assertEquals("doc-1", settings.repairDocId)
        assertEquals("push", settings.repairAction)

        settings.clearRepair()
        assertNull(settings.repairDocId)
        assertNull(settings.repairAction)
    }
}
