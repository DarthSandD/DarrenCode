package com.darrencode.backup

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.darrencode.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Scheduled backups in the background, through WorkManager.
 *
 * This replaces check-on-launch as the mechanism behind the Daily and
 * On change schedules: WorkManager persists its queue itself, so the work
 * survives the app being closed, the device rebooting and the app being
 * updated, with no boot receiver of ours involved. (The app already
 * declares RECEIVE_BOOT_COMPLETED for the local server; WorkManager uses
 * the same permission to put its queue back after a reboot.)
 * [BackupManager.maybeBackupOnLaunch] can stay as a belt-and-braces check
 * or go; it is no longer what makes the schedule true.
 *
 * Encrypted backups never run here. The passphrase is never stored, by
 * design, so a background job has nothing to encrypt with, and quietly
 * writing an unencrypted archive instead would break the promise the
 * encryption switch makes. The worker records the problem in plain words
 * and fails; the user runs that backup by hand.
 */
class BackupWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val context = applicationContext
        val settings = BackupSettings(context)
        val kind = BackupWorkKind.fromName(inputData.getString(KEY_KIND))
        val dueOnChange = kind != BackupWorkKind.DAILY && backupDueOnLaunch(
            schedule = BackupSchedule.ON_CHANGE,
            lastBackupAtMillis = settings.lastBackupAtMillis,
            newestSettingsMtimeMillis = BackupManager.newestSettingsMtime(
                BackupManager.homeDir(context)
            ),
            nowMillis = System.currentTimeMillis(),
        )
        when (backupWorkVerdict(kind, settings.schedule, settings.encryptionEnabled, dueOnChange)) {
            BackupWorkVerdict.SKIP -> Result.success()
            BackupWorkVerdict.BLOCKED_ENCRYPTION -> {
                settings.recordProblem(ENCRYPTED_BACKUP_PROBLEM)
                Logger.i(TAG, "Scheduled backup skipped: encryption is on and no passphrase is stored")
                Result.failure()
            }
            BackupWorkVerdict.RUN -> runBackup(context, settings)
        }
    }

    private fun runBackup(context: Context, settings: BackupSettings): Result {
        val outcome = try {
            BackupManager.backupNow(context)
        } catch (e: Exception) {
            Logger.w(TAG, "Scheduled backup threw: ${e.javaClass.simpleName}")
            val problem = "Scheduled backup failed. Open Backup and tap Back up now."
            settings.recordProblem(problem)
            return if (runAttemptCount < MAX_RETRY_ATTEMPTS) Result.retry() else Result.failure()
        }
        if (outcome.ok) {
            // A partial success (one destination worked, one did not) is
            // still a success here: retrying at once would write a second
            // local archive to chase the failed half, and the next
            // scheduled run retries it anyway. The problem stays recorded
            // so the Backup screen can say which half failed.
            settings.recordProblem(outcome.problems.takeIf { it.isNotEmpty() }?.joinToString("\n"))
            Logger.i(TAG, "Scheduled backup finished: ${outcome.where.size} destination(s)")
            return Result.success()
        }
        val problems = outcome.problems.ifEmpty { listOf("Scheduled backup failed.") }
        settings.recordProblem(problems.joinToString("\n"))
        Logger.w(TAG, "Scheduled backup failed: ${problems.size} problem(s)")
        return when (classifyBackupFailure(problems, runAttemptCount)) {
            BackupFailureKind.TRANSIENT -> Result.retry()
            BackupFailureKind.CONFIG -> Result.failure()
        }
    }

    companion object {
        private const val TAG = "BackupWorker"

        internal const val KEY_KIND = "backup_work_kind"

        /** Retries after the first attempt before a transient failure gives up. */
        internal const val MAX_RETRY_ATTEMPTS = 3

        internal const val ENCRYPTED_BACKUP_PROBLEM =
            "Encrypted backup needs your passphrase. Open Backup and tap Back up now."
    }
}

/** Which piece of scheduled work a [BackupWorker] run is. */
internal enum class BackupWorkKind {
    DAILY,
    ON_CHANGE_PERIODIC,
    ON_CHANGE_NOW,
    ;

    companion object {
        /** Unknown or missing input is treated as the daily run. */
        fun fromName(name: String?): BackupWorkKind =
            entries.firstOrNull { it.name == name } ?: DAILY
    }
}

internal enum class BackupWorkVerdict { RUN, SKIP, BLOCKED_ENCRYPTION }

/**
 * Whether a worker run should back up, skip quietly, or stop on the
 * encryption rule. Pure, so the rule is unit tested without Android.
 *
 * A run whose schedule no longer matches the settings (the user switched
 * to Manual after the work was queued, and the cancel has not landed yet)
 * skips: the settings are the truth, the queue is only a copy of them.
 * The on-change runs also skip when nothing changed since the last
 * backup, which is what makes a 15-minute check cheap enough to leave on.
 */
internal fun backupWorkVerdict(
    kind: BackupWorkKind,
    schedule: BackupSchedule,
    encryptionEnabled: Boolean,
    dueOnChange: Boolean,
): BackupWorkVerdict {
    val scheduleMatches = when (kind) {
        BackupWorkKind.DAILY -> schedule == BackupSchedule.DAILY
        BackupWorkKind.ON_CHANGE_PERIODIC, BackupWorkKind.ON_CHANGE_NOW ->
            schedule == BackupSchedule.ON_CHANGE
    }
    if (!scheduleMatches) return BackupWorkVerdict.SKIP
    if (kind != BackupWorkKind.DAILY && !dueOnChange) return BackupWorkVerdict.SKIP
    if (encryptionEnabled) return BackupWorkVerdict.BLOCKED_ENCRYPTION
    return BackupWorkVerdict.RUN
}

internal enum class BackupFailureKind { TRANSIENT, CONFIG }

/**
 * Whether a failed backup is worth a WorkManager retry. Problems the user
 * has to fix (no folder chosen, Drive not signed in, Drive unavailable on
 * this install) fail at once instead of retrying into the same wall; the
 * recorded problem is what tells them. Anything else is treated as
 * transient (a network drop, Drive timing out) up to the attempt cap, so
 * a failure that never clears still stops.
 */
internal fun classifyBackupFailure(problems: List<String>, runAttemptCount: Int): BackupFailureKind {
    val configMarkers = listOf(
        "not signed in",
        "No backup folder",
        "not available on this install",
        "passphrase",
        "would not accept",
        "could not be opened",
    )
    if (problems.any { problem -> configMarkers.any { it in problem } }) {
        return BackupFailureKind.CONFIG
    }
    return if (runAttemptCount < BackupWorker.MAX_RETRY_ATTEMPTS) {
        BackupFailureKind.TRANSIENT
    } else {
        BackupFailureKind.CONFIG
    }
}

/** Whether this destination needs a network before a backup can run. */
internal fun backupNeedsNetwork(destination: BackupDestination): Boolean =
    destination != BackupDestination.LOCAL

/**
 * The constraints a scheduled backup runs under. Cloud and Both wait for
 * any connected network, so an offline phone defers the run instead of
 * recording a failure; Local needs nothing.
 *
 * Deliberately no charging or battery-not-low requirement. A backup is a
 * small archive and one short upload, and a charging requirement can
 * starve a daily backup for days on a phone that is charged briefly or
 * at odd hours, which is a worse failure than the battery a backup uses.
 */
internal fun backupConstraints(destination: BackupDestination): Constraints =
    Constraints.Builder()
        .setRequiredNetworkType(
            if (backupNeedsNetwork(destination)) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED
        )
        .build()

/** Which pieces of work a schedule keeps queued. Pure; see [BackupScheduler.sync]. */
internal data class BackupSchedulePlan(
    val dailyPeriodic: Boolean,
    val onChangePeriodic: Boolean,
    val cancelOnChangeNow: Boolean,
)

internal fun backupSchedulePlan(schedule: BackupSchedule): BackupSchedulePlan = when (schedule) {
    BackupSchedule.MANUAL -> BackupSchedulePlan(
        dailyPeriodic = false,
        onChangePeriodic = false,
        cancelOnChangeNow = true,
    )
    BackupSchedule.DAILY -> BackupSchedulePlan(
        dailyPeriodic = true,
        onChangePeriodic = false,
        cancelOnChangeNow = true,
    )
    BackupSchedule.ON_CHANGE -> BackupSchedulePlan(
        dailyPeriodic = false,
        onChangePeriodic = true,
        // A debounced check already queued stays: it is the "something
        // just changed" run, and cancelling it here would lose exactly
        // the backup the user is waiting for.
        cancelOnChangeNow = false,
    )
}

/**
 * Keeps WorkManager's queue matching [BackupSettings]. Call [sync] after
 * every change to the schedule or the destination (the destination decides
 * the network constraint, so it is part of the queued work), and once at
 * app start so an install that predates WorkManager, or a queue cleared
 * by the system, heals itself.
 */
object BackupScheduler {

    private const val TAG = "BackupScheduler"

    internal const val DAILY_WORK_NAME = "darrencode-backup-daily"
    internal const val ON_CHANGE_WORK_NAME = "darrencode-backup-on-change"
    internal const val ON_CHANGE_NOW_WORK_NAME = "darrencode-backup-on-change-now"

    /** Daily means once a day, with a wide flex window so the system can batch it. */
    internal const val DAILY_PERIOD_HOURS = 24L
    internal const val DAILY_FLEX_HOURS = 6L

    /**
     * The on-change check runs at WorkManager's minimum periodic interval
     * and only backs up when a settings file actually changed since the
     * last backup, so most runs read a few file timestamps and stop.
     */
    internal const val ON_CHANGE_PERIOD_MINUTES = 15L

    /** How long a change waits for more changes before backing up. */
    internal const val ON_CHANGE_DEBOUNCE_MINUTES = 5L

    fun sync(context: Context) {
        val appContext = context.applicationContext
        val settings = BackupSettings(appContext)
        val plan = backupSchedulePlan(settings.schedule)
        try {
            val workManager = WorkManager.getInstance(appContext)
            if (plan.dailyPeriodic) {
                workManager.enqueueUniquePeriodicWork(
                    DAILY_WORK_NAME,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    dailyRequest(settings.destination),
                )
            } else {
                workManager.cancelUniqueWork(DAILY_WORK_NAME)
            }
            if (plan.onChangePeriodic) {
                workManager.enqueueUniquePeriodicWork(
                    ON_CHANGE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    onChangePeriodicRequest(settings.destination),
                )
            } else {
                workManager.cancelUniqueWork(ON_CHANGE_WORK_NAME)
            }
            if (plan.cancelOnChangeNow) {
                workManager.cancelUniqueWork(ON_CHANGE_NOW_WORK_NAME)
            }
        } catch (e: Exception) {
            // WorkManager failing to initialise must not crash a settings
            // change, but it must not be silent either when a schedule is
            // on: the recorded problem is what the Backup screen shows.
            Logger.w(TAG, "Could not sync scheduled backup: ${e.javaClass.simpleName}")
            if (settings.schedule != BackupSchedule.MANUAL) {
                settings.recordProblem(
                    "Scheduled backup could not be set up on this phone. " +
                        "Back up by hand from this screen."
                )
            }
        }
    }

    /**
     * Queues one debounced on-change check, for callers that know a
     * settings file just changed (a settings save, an editor close).
     * REPLACE is the debounce: each new change pushes the run out by
     * [ON_CHANGE_DEBOUNCE_MINUTES] again, so a burst of edits makes one
     * backup. Safe to call whatever the schedule is; it only queues when
     * On change is selected. The 15-minute periodic check remains the
     * backstop for changes nobody reported.
     */
    fun enqueueOnChangeCheck(context: Context) {
        val appContext = context.applicationContext
        val settings = BackupSettings(appContext)
        if (settings.schedule != BackupSchedule.ON_CHANGE) return
        try {
            WorkManager.getInstance(appContext).enqueueUniqueWork(
                ON_CHANGE_NOW_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                onChangeNowRequest(settings.destination),
            )
        } catch (e: Exception) {
            Logger.w(TAG, "Could not queue on-change backup check: ${e.javaClass.simpleName}")
        }
    }

    internal fun dailyRequest(destination: BackupDestination): PeriodicWorkRequest =
        PeriodicWorkRequestBuilder<BackupWorker>(
            DAILY_PERIOD_HOURS, TimeUnit.HOURS,
            DAILY_FLEX_HOURS, TimeUnit.HOURS,
        )
            .setConstraints(backupConstraints(destination))
            .setInputData(workDataOf(BackupWorker.KEY_KIND to BackupWorkKind.DAILY.name))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .build()

    internal fun onChangePeriodicRequest(destination: BackupDestination): PeriodicWorkRequest =
        PeriodicWorkRequestBuilder<BackupWorker>(ON_CHANGE_PERIOD_MINUTES, TimeUnit.MINUTES)
            .setConstraints(backupConstraints(destination))
            .setInputData(
                workDataOf(BackupWorker.KEY_KIND to BackupWorkKind.ON_CHANGE_PERIODIC.name)
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .build()

    internal fun onChangeNowRequest(destination: BackupDestination): OneTimeWorkRequest =
        OneTimeWorkRequestBuilder<BackupWorker>()
            .setInitialDelay(ON_CHANGE_DEBOUNCE_MINUTES, TimeUnit.MINUTES)
            .setConstraints(backupConstraints(destination))
            .setInputData(
                workDataOf(BackupWorker.KEY_KIND to BackupWorkKind.ON_CHANGE_NOW.name)
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .build()

    private const val BACKOFF_MINUTES = 15L
}
