package com.picpocket.app.drive.sync

/** Result of the most recent sync attempt, persisted so it survives process death. */
enum class SyncOutcome {
    NEVER,
    RUNNING,
    COMPLETED,
    FAILED,
    SKIPPED,
    INTERRUPTED,
}
