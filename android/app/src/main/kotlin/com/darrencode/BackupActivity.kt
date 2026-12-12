package com.darrencode

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.darrencode.backup.BackupArchive
import com.darrencode.backup.BackupDestination
import com.darrencode.backup.BackupManager
import com.darrencode.backup.BackupSchedule
import com.darrencode.backup.BackupSettings
import com.darrencode.util.Logger
import com.darrencode.util.drawBehindSystemBars
import com.darrencode.util.padForSystemBars
import java.text.DateFormat
import java.util.Date

/**
 * Backup settings, in the app's own native design: the same toolbar and
 * cards as [ToolchainActivity], the other native settings screen.
 *
 * Routes in, none of them a launcher entry of its own: the launcher
 * shortcut SplashActivity publishes, the `darrencode.backupSettings`
 * command the bundled SAF-bridge extension sends through the
 * BroadcastChannel relay to `AndroidBridge.openBackupSettings`, and the
 * first-launch restore offer, which opens this screen in
 * [EXTRA_FIRST_LAUNCH_RESTORE] mode so the folder pick, inspection and
 * summary below are the one restore flow everywhere.
 */
class BackupActivity : AppCompatActivity() {

    private val tag = "BackupActivity"
    private lateinit var settings: BackupSettings

    /** What the folder picker is for, once it answers. */
    private enum class FolderPurpose { CHOOSE, RESTORE }

    private var folderPurpose = FolderPurpose.CHOOSE
    private var firstLaunchRestore = false
    private var busy = false

    private val folderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) {
            if (firstLaunchRestore) finish()
            return@registerForActivityResult
        }
        rememberFolder(uri)
        if (folderPurpose == FolderPurpose.RESTORE) restoreFromFolder()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        drawBehindSystemBars()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_backup)
        findViewById<View>(R.id.backupRoot).padForSystemBars()
        settings = BackupSettings(this)

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }

        val destinationGroup = findViewById<RadioGroup>(R.id.destinationGroup)
        destinationGroup.check(
            when (settings.destination) {
                BackupDestination.LOCAL -> R.id.destinationLocal
                BackupDestination.CLOUD -> R.id.destinationCloud
                BackupDestination.BOTH -> R.id.destinationBoth
            }
        )
        destinationGroup.setOnCheckedChangeListener { _, checkedId ->
            settings.destination = when (checkedId) {
                R.id.destinationCloud -> BackupDestination.CLOUD
                R.id.destinationBoth -> BackupDestination.BOTH
                else -> BackupDestination.LOCAL
            }
        }

        val scheduleGroup = findViewById<RadioGroup>(R.id.scheduleGroup)
        scheduleGroup.check(
            when (settings.schedule) {
                BackupSchedule.MANUAL -> R.id.scheduleManual
                BackupSchedule.ON_CHANGE -> R.id.scheduleChange
                BackupSchedule.DAILY -> R.id.scheduleDaily
            }
        )
        scheduleGroup.setOnCheckedChangeListener { _, checkedId ->
            settings.schedule = when (checkedId) {
                R.id.scheduleChange -> BackupSchedule.ON_CHANGE
                R.id.scheduleDaily -> BackupSchedule.DAILY
                else -> BackupSchedule.MANUAL
            }
        }

        findViewById<Button>(R.id.keepLessButton).setOnClickListener {
            settings.keepCount = settings.keepCount - 1
            refresh()
        }
        findViewById<Button>(R.id.keepMoreButton).setOnClickListener {
            settings.keepCount = settings.keepCount + 1
            refresh()
        }
        findViewById<Button>(R.id.chooseFolderButton).setOnClickListener {
            folderPurpose = FolderPurpose.CHOOSE
            folderPicker.launch(null)
        }
        findViewById<Button>(R.id.backupNowButton).setOnClickListener { backUpNow() }
        findViewById<Button>(R.id.restoreFolderButton).setOnClickListener {
            if (settings.localFolderUri == null) {
                folderPurpose = FolderPurpose.RESTORE
                folderPicker.launch(null)
            } else {
                restoreFromFolder()
            }
        }
        findViewById<Button>(R.id.restoreDriveButton).setOnClickListener { restoreFromDrive() }

        refresh()

        firstLaunchRestore = intent?.getBooleanExtra(EXTRA_FIRST_LAUNCH_RESTORE, false) == true
        if (firstLaunchRestore && savedInstanceState == null) {
            // Straight to the folder pick: the offer dialog in Splash has
            // already asked, and this screen is the restore flow itself.
            folderPurpose = FolderPurpose.RESTORE
            // Posted, so the launch happens once this screen is started
            // rather than inside onCreate.
            window.decorView.post { folderPicker.launch(null) }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::settings.isInitialized) refresh()
    }

    private fun refresh() {
        val lastText = findViewById<TextView>(R.id.lastBackupText)
        if (settings.lastBackupAtMillis == 0L) {
            lastText.text = getString(R.string.backup_last_none)
        } else {
            lastText.text = getString(
                R.string.backup_last_done,
                formatWhen(settings.lastBackupAtMillis),
                settings.lastBackupWhere ?: "",
                settings.lastBackupFileCount,
                formatBytes(settings.lastBackupSizeBytes),
            )
        }
        findViewById<TextView>(R.id.keepValueText).text =
            getString(R.string.backup_keep_value, settings.keepCount)
        val folderText = findViewById<TextView>(R.id.folderText)
        val folderName = settings.localFolderName
        folderText.text = if (folderName == null) {
            getString(R.string.backup_folder_none)
        } else {
            getString(R.string.backup_folder_chosen, folderName)
        }
        findViewById<Button>(R.id.chooseFolderButton).text = getString(
            if (folderName == null) R.string.backup_choose_folder else R.string.backup_change_folder
        )
        findViewById<TextView>(R.id.driveText).text = getString(
            when (BackupManager.driveStatus(this)) {
                BackupManager.DriveStatus.READY -> R.string.backup_drive_ready
                BackupManager.DriveStatus.NOT_SIGNED_IN -> R.string.backup_drive_not_signed_in
                BackupManager.DriveStatus.UNAVAILABLE -> R.string.backup_drive_unavailable
            }
        )
    }

    private fun rememberFolder(uri: Uri) {
        try {
            BackupManager.rememberLocalFolder(this, uri)
        } catch (e: SecurityException) {
            Logger.w(tag, "Folder permission could not be kept: ${e.javaClass.simpleName}")
        }
        refresh()
    }

    private fun setBusy(value: Boolean, status: String? = null) {
        busy = value
        findViewById<Button>(R.id.backupNowButton).isEnabled = !value
        findViewById<Button>(R.id.restoreFolderButton).isEnabled = !value
        findViewById<Button>(R.id.restoreDriveButton).isEnabled = !value
        val statusText = findViewById<TextView>(R.id.statusText)
        statusText.visibility = if (status == null) View.GONE else View.VISIBLE
        statusText.text = status ?: ""
    }

    private fun backUpNow() {
        if (busy) return
        if (settings.destination != BackupDestination.CLOUD && settings.localFolderUri == null) {
            // No folder yet: choosing one is the next step, not an error.
            folderPurpose = FolderPurpose.CHOOSE
            folderPicker.launch(null)
            return
        }
        setBusy(true, getString(R.string.backup_working))
        val appContext = applicationContext
        Thread {
            val outcome = BackupManager.backupNow(appContext)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val message = when {
                    outcome.ok && outcome.problems.isEmpty() -> getString(
                        R.string.backup_done,
                        outcome.where.joinToString(" and "),
                        outcome.fileCount,
                        formatBytes(outcome.sizeBytes),
                    )
                    outcome.ok -> getString(
                        R.string.backup_partial,
                        outcome.where.joinToString(" and "),
                        outcome.problems.joinToString(" "),
                    )
                    else -> getString(
                        R.string.backup_failed,
                        outcome.problems.joinToString(" "),
                    )
                }
                setBusy(false, message)
                refresh()
            }
        }.apply { isDaemon = true; name = "darrencode-backup-now" }.start()
    }

    private fun restoreFromFolder() {
        if (busy) return
        setBusy(true, getString(R.string.backup_working))
        val appContext = applicationContext
        Thread {
            val inspection = try {
                BackupManager.inspectNewestLocalBackup(appContext)
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        setBusy(false, getString(R.string.backup_restore_failed, e.message ?: ""))
                    }
                }
                return@Thread
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                setBusy(false)
                if (inspection == null) {
                    setBusy(false, getString(R.string.backup_restore_none))
                } else {
                    showRestoreSummary(inspection)
                }
            }
        }.apply { isDaemon = true; name = "darrencode-restore-inspect" }.start()
    }

    private fun restoreFromDrive() {
        if (busy) return
        setBusy(true, getString(R.string.backup_working))
        val appContext = applicationContext
        Thread {
            try {
                val bytes = BackupManager.downloadNewestFromDrive(appContext)
                val inspection = BackupArchive.inspectBytes(bytes)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    setBusy(false)
                    showRestoreSummary(inspection)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        setBusy(false, getString(R.string.backup_restore_failed, e.message ?: ""))
                    }
                }
            }
        }.apply { isDaemon = true; name = "darrencode-restore-drive" }.start()
    }

    /**
     * The dry-run summary, before anything is written. A damaged or
     * newer-schema backup gets the explanation and no Restore button.
     */
    private fun showRestoreSummary(inspection: BackupArchive.Inspection) {
        val plan = BackupArchive.planRestore(BackupManager.homeDir(this), inspection)
        val manifest = inspection.manifest
        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.backup_restore_summary_title)
            .setNegativeButton(R.string.backup_restore_cancel) { _, _ ->
                if (firstLaunchRestore) finish()
            }
            .setOnCancelListener { if (firstLaunchRestore) finish() }
        when {
            inspection.newerSchema -> builder.setMessage(R.string.backup_restore_summary_newer_schema)
            !inspection.verified -> builder.setMessage(
                getString(R.string.backup_restore_summary_damaged, inspection.problems.first())
            )
            else -> {
                val categories = plan.byCategory.entries
                    .sortedBy { it.key }
                    .joinToString(", ") { (category, count) -> "${categoryName(category)} ($count)" }
                val writes = plan.creates + plan.overwrites + plan.newerLocal.size
                var message = if (writes == 0) {
                    getString(R.string.backup_restore_nothing)
                } else {
                    getString(
                        R.string.backup_restore_summary,
                        formatWhen(manifest.createdAtMillis),
                        manifest.appVersion,
                        writes,
                        categories,
                        plan.overwrites,
                    )
                }
                if (plan.newerLocal.isNotEmpty()) {
                    message += "\n\n" + getString(
                        R.string.backup_restore_summary_newer_local, plan.newerLocal.size
                    )
                }
                builder.setMessage(message)
                builder.setPositiveButton(R.string.backup_restore_confirm) { _, _ ->
                    applyRestore(inspection, force = plan.newerLocal.isNotEmpty())
                }
            }
        }
        builder.show()
    }

    private fun applyRestore(inspection: BackupArchive.Inspection, force: Boolean) {
        setBusy(true, getString(R.string.backup_working))
        val appContext = applicationContext
        Thread {
            try {
                val result = BackupArchive.restore(
                    BackupManager.homeDir(appContext),
                    inspection,
                    force,
                    System.currentTimeMillis(),
                )
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    setBusy(false, getString(R.string.backup_restore_done, result.restored))
                    refresh()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        setBusy(false, getString(R.string.backup_restore_failed, e.message ?: ""))
                    }
                }
            }
        }.apply { isDaemon = true; name = "darrencode-restore-apply" }.start()
    }

    private fun categoryName(category: String): String = getString(
        when (category) {
            "styx" -> R.string.backup_category_styx
            "claude" -> R.string.backup_category_claude
            "hermes" -> R.string.backup_category_hermes
            "backup" -> R.string.backup_category_backup
            else -> R.string.backup_category_editor
        }
    )

    private fun formatWhen(millis: Long): String =
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.0f KB".format(bytes / 1024.0)
        else -> "%.1f MB".format(bytes / (1024.0 * 1024))
    }

    companion object {
        /** Open straight into the restore folder pick (first-launch offer). */
        const val EXTRA_FIRST_LAUNCH_RESTORE = "com.darrencode.extra.FIRST_LAUNCH_RESTORE"

        fun firstLaunchRestoreIntent(context: android.content.Context): Intent =
            Intent(context, BackupActivity::class.java)
                .putExtra(EXTRA_FIRST_LAUNCH_RESTORE, true)
    }
}
