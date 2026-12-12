package com.darrencode.backup

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/** Where a backup goes. */
enum class BackupDestination { LOCAL, CLOUD, BOTH }

/**
 * When a backup runs on its own. Daily and on-change run in the
 * background through WorkManager (see BackupScheduler), so they fire
 * with the app closed and survive a reboot. Check-on-launch
 * ([BackupManager.maybeBackupOnLaunch]) stays as a fallback for the
 * case where the system defers background work for a long stretch.
 */
enum class BackupSchedule { MANUAL, ON_CHANGE, DAILY }

/**
 * The Backup screen's preferences, in the same `darrencode`
 * SharedPreferences file every other native setting uses.
 */
class BackupSettings(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("darrencode", Context.MODE_PRIVATE)

    var destination: BackupDestination
        get() = BackupDestination.entries.firstOrNull { it.name == prefs.getString(KEY_DESTINATION, null) }
            ?: BackupDestination.LOCAL
        set(value) = prefs.edit { putString(KEY_DESTINATION, value.name) }

    var schedule: BackupSchedule
        get() = BackupSchedule.entries.firstOrNull { it.name == prefs.getString(KEY_SCHEDULE, null) }
            ?: BackupSchedule.MANUAL
        set(value) = prefs.edit { putString(KEY_SCHEDULE, value.name) }

    /** How many local backups to keep; older ones are pruned after a backup. */
    var keepCount: Int
        get() = prefs.getInt(KEY_KEEP, DEFAULT_KEEP).coerceIn(MIN_KEEP, MAX_KEEP)
        set(value) = prefs.edit { putInt(KEY_KEEP, value.coerceIn(MIN_KEEP, MAX_KEEP)) }

    /** The SAF tree URI of the folder the user picked, or null. */
    var localFolderUri: String?
        get() = prefs.getString(KEY_FOLDER_URI, null)
        set(value) = prefs.edit { putString(KEY_FOLDER_URI, value) }

    /** The picked folder's display name, for the settings row. */
    var localFolderName: String?
        get() = prefs.getString(KEY_FOLDER_NAME, null)
        set(value) = prefs.edit { putString(KEY_FOLDER_NAME, value) }

    val lastBackupAtMillis: Long get() = prefs.getLong(KEY_LAST_AT, 0L)
    val lastBackupWhere: String? get() = prefs.getString(KEY_LAST_WHERE, null)
    val lastBackupFileCount: Int get() = prefs.getInt(KEY_LAST_FILES, 0)
    val lastBackupSizeBytes: Long get() = prefs.getLong(KEY_LAST_SIZE, 0L)

    fun recordBackup(atMillis: Long, where: String, fileCount: Int, sizeBytes: Long) {
        prefs.edit {
            putLong(KEY_LAST_AT, atMillis)
            putString(KEY_LAST_WHERE, where)
            putInt(KEY_LAST_FILES, fileCount)
            putLong(KEY_LAST_SIZE, sizeBytes)
            remove(KEY_LAST_PROBLEM)
        }
    }

    /**
     * Whether backups are encrypted with a passphrase. The passphrase
     * itself is never stored anywhere; it is asked for at backup and
     * restore time. That means a scheduled background backup cannot
     * run while encryption is on, and the Backup screen says so.
     */
    var encryptionEnabled: Boolean
        get() = prefs.getBoolean(KEY_ENCRYPTION, false)
        set(value) = prefs.edit { putBoolean(KEY_ENCRYPTION, value) }

    /** The last backup problem in plain words, or null when the last run was clean. */
    val lastBackupProblem: String? get() = prefs.getString(KEY_LAST_PROBLEM, null)

    fun recordProblem(problem: String?) {
        prefs.edit {
            if (problem == null) remove(KEY_LAST_PROBLEM) else putString(KEY_LAST_PROBLEM, problem)
        }
    }

    /**
     * The first-launch restore offer has been answered (either way). Same
     * asked-until-answered shape as the toolchain picker flag.
     */
    var restoreOfferAnswered: Boolean
        get() = prefs.getBoolean(KEY_RESTORE_OFFER_ANSWERED, false)
        set(value) = prefs.edit { putBoolean(KEY_RESTORE_OFFER_ANSWERED, value) }

    companion object {
        const val DEFAULT_KEEP = 5
        const val MIN_KEEP = 1
        const val MAX_KEEP = 50

        private const val KEY_DESTINATION = "backup_destination"
        private const val KEY_SCHEDULE = "backup_schedule"
        private const val KEY_KEEP = "backup_keep_count"
        private const val KEY_FOLDER_URI = "backup_local_folder_uri"
        private const val KEY_FOLDER_NAME = "backup_local_folder_name"
        private const val KEY_LAST_AT = "backup_last_at"
        private const val KEY_LAST_WHERE = "backup_last_where"
        private const val KEY_LAST_FILES = "backup_last_files"
        private const val KEY_LAST_SIZE = "backup_last_size"
        private const val KEY_RESTORE_OFFER_ANSWERED = "backup_restore_offer_answered"
        private const val KEY_ENCRYPTION = "backup_encryption_enabled"
        private const val KEY_LAST_PROBLEM = "backup_last_problem"
    }
}

/**
 * Whether an automatic backup is due at launch. Pure so the rule is unit
 * tested without Android.
 *
 * A schedule with no backup ever taken is due immediately: choosing Daily
 * and never getting a first backup would be a silent no-op.
 */
internal fun backupDueOnLaunch(
    schedule: BackupSchedule,
    lastBackupAtMillis: Long,
    newestSettingsMtimeMillis: Long,
    nowMillis: Long,
): Boolean = when (schedule) {
    BackupSchedule.MANUAL -> false
    BackupSchedule.DAILY ->
        lastBackupAtMillis == 0L || nowMillis - lastBackupAtMillis >= DAY_MILLIS
    BackupSchedule.ON_CHANGE ->
        lastBackupAtMillis == 0L || newestSettingsMtimeMillis > lastBackupAtMillis
}

internal const val DAY_MILLIS = 24L * 60 * 60 * 1000
