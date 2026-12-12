package com.darrencode.backup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The scheduled-backup decisions, as pure functions: what gets queued for
 * each schedule, when a queued run actually backs up, and which failures
 * are worth a retry. WorkManager itself is Android's to test; what is
 * ours is the policy handed to it.
 */
class BackupWorkerTest {

    @Test
    fun `only cloud destinations wait for a network`() {
        assertFalse(backupNeedsNetwork(BackupDestination.LOCAL))
        assertTrue(backupNeedsNetwork(BackupDestination.CLOUD))
        assertTrue(backupNeedsNetwork(BackupDestination.BOTH))
    }

    @Test
    fun `each schedule queues exactly its own work`() {
        val manual = backupSchedulePlan(BackupSchedule.MANUAL)
        assertFalse(manual.dailyPeriodic)
        assertFalse(manual.onChangePeriodic)
        assertTrue(manual.cancelOnChangeNow)

        val daily = backupSchedulePlan(BackupSchedule.DAILY)
        assertTrue(daily.dailyPeriodic)
        assertFalse(daily.onChangePeriodic)
        assertTrue(daily.cancelOnChangeNow)

        val onChange = backupSchedulePlan(BackupSchedule.ON_CHANGE)
        assertFalse(onChange.dailyPeriodic)
        assertTrue(onChange.onChangePeriodic)
        // A debounced check already queued is the backup the user is
        // waiting for; syncing the schedule must not cancel it.
        assertFalse(onChange.cancelOnChangeNow)
    }

    @Test
    fun `periods respect WorkManager minimums and the daily flex fits its period`() {
        assertEquals(24L, BackupScheduler.DAILY_PERIOD_HOURS)
        assertTrue(BackupScheduler.DAILY_FLEX_HOURS in 1 until BackupScheduler.DAILY_PERIOD_HOURS)
        // 15 minutes is WorkManager's minimum periodic interval.
        assertTrue(BackupScheduler.ON_CHANGE_PERIOD_MINUTES >= 15L)
        assertEquals(5L, BackupScheduler.ON_CHANGE_DEBOUNCE_MINUTES)
    }

    @Test
    fun `unique work names are distinct`() {
        val names = setOf(
            BackupScheduler.DAILY_WORK_NAME,
            BackupScheduler.ON_CHANGE_WORK_NAME,
            BackupScheduler.ON_CHANGE_NOW_WORK_NAME,
        )
        assertEquals(3, names.size)
    }

    @Test
    fun `a daily run backs up, and only under the daily schedule`() {
        assertEquals(
            BackupWorkVerdict.RUN,
            backupWorkVerdict(BackupWorkKind.DAILY, BackupSchedule.DAILY, false, dueOnChange = false),
        )
        assertEquals(
            BackupWorkVerdict.SKIP,
            backupWorkVerdict(BackupWorkKind.DAILY, BackupSchedule.MANUAL, false, dueOnChange = false),
        )
        assertEquals(
            BackupWorkVerdict.SKIP,
            backupWorkVerdict(BackupWorkKind.DAILY, BackupSchedule.ON_CHANGE, false, dueOnChange = true),
        )
    }

    @Test
    fun `on-change runs back up only when something changed`() {
        for (kind in listOf(BackupWorkKind.ON_CHANGE_PERIODIC, BackupWorkKind.ON_CHANGE_NOW)) {
            assertEquals(
                BackupWorkVerdict.RUN,
                backupWorkVerdict(kind, BackupSchedule.ON_CHANGE, false, dueOnChange = true),
            )
            assertEquals(
                BackupWorkVerdict.SKIP,
                backupWorkVerdict(kind, BackupSchedule.ON_CHANGE, false, dueOnChange = false),
            )
            assertEquals(
                BackupWorkVerdict.SKIP,
                backupWorkVerdict(kind, BackupSchedule.DAILY, false, dueOnChange = true),
            )
        }
    }

    @Test
    fun `encryption blocks every scheduled run instead of backing up in the clear`() {
        assertEquals(
            BackupWorkVerdict.BLOCKED_ENCRYPTION,
            backupWorkVerdict(BackupWorkKind.DAILY, BackupSchedule.DAILY, true, dueOnChange = false),
        )
        assertEquals(
            BackupWorkVerdict.BLOCKED_ENCRYPTION,
            backupWorkVerdict(
                BackupWorkKind.ON_CHANGE_PERIODIC, BackupSchedule.ON_CHANGE, true, dueOnChange = true
            ),
        )
        // Nothing changed, so there is nothing to block and no problem to
        // record yet; the block lands when a backup is actually due.
        assertEquals(
            BackupWorkVerdict.SKIP,
            backupWorkVerdict(
                BackupWorkKind.ON_CHANGE_PERIODIC, BackupSchedule.ON_CHANGE, true, dueOnChange = false
            ),
        )
        assertEquals(
            "Encrypted backup needs your passphrase. Open Backup and tap Back up now.",
            BackupWorker.ENCRYPTED_BACKUP_PROBLEM,
        )
    }

    @Test
    fun `problems only the user can fix are not retried`() {
        val configProblems = listOf(
            "Google Drive: Google Drive is not signed in yet",
            "This phone folder: No backup folder chosen yet",
            "Google Drive: Drive backup is not available on this install",
            BackupWorker.ENCRYPTED_BACKUP_PROBLEM,
        )
        for (problem in configProblems) {
            assertEquals(
                BackupFailureKind.CONFIG,
                classifyBackupFailure(listOf(problem), runAttemptCount = 0),
                problem,
            )
        }
    }

    @Test
    fun `transient problems retry up to the cap, then stop`() {
        val problems = listOf("Google Drive: Google Drive took too long to answer")
        assertEquals(BackupFailureKind.TRANSIENT, classifyBackupFailure(problems, 0))
        assertEquals(
            BackupFailureKind.TRANSIENT,
            classifyBackupFailure(problems, BackupWorker.MAX_RETRY_ATTEMPTS - 1),
        )
        assertEquals(
            BackupFailureKind.CONFIG,
            classifyBackupFailure(problems, BackupWorker.MAX_RETRY_ATTEMPTS),
        )
    }

    @Test
    fun `unknown work kind reads as the daily run`() {
        assertEquals(BackupWorkKind.DAILY, BackupWorkKind.fromName(null))
        assertEquals(BackupWorkKind.DAILY, BackupWorkKind.fromName("nonsense"))
        assertEquals(
            BackupWorkKind.ON_CHANGE_NOW,
            BackupWorkKind.fromName(BackupWorkKind.ON_CHANGE_NOW.name),
        )
    }
}
