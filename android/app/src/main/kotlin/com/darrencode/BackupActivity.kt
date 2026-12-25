package com.darrencode

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.darrencode.backup.BackupArchive
import com.darrencode.backup.BackupDestination
import com.darrencode.backup.BackupManager
import com.darrencode.backup.BackupScheduler
import com.darrencode.backup.DriveAuth
import com.google.android.material.materialswitch.MaterialSwitch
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

        // Minimal first screen, same shape as Background Survival: status,
        // Back up now, Restore links. Destination, schedule, retention,
        // folder, Drive and encryption live behind Advanced.
        val advancedSection = findViewById<View>(R.id.advancedSection)
        val advancedToggle = findViewById<Button>(R.id.advancedToggleButton)
        advancedToggle.setOnClickListener {
            val show = advancedSection.visibility != View.VISIBLE
            advancedSection.visibility = if (show) View.VISIBLE else View.GONE
            advancedToggle.setText(
                if (show) R.string.backup_advanced_hide else R.string.backup_advanced_show
            )
        }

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
            BackupScheduler.sync(this)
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
            BackupScheduler.sync(this)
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
        findViewById<Button>(R.id.driveSignInButton).setOnClickListener { signInToDrive() }
        findViewById<Button>(R.id.driveSignOutButton).setOnClickListener { signOutOfDrive() }
        val encryptionSwitch = findViewById<MaterialSwitch>(R.id.encryptionSwitch)
        encryptionSwitch.isChecked = settings.encryptionEnabled
        encryptionSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked && !settings.encryptionEnabled) {
                // Confirm the passphrase once here so a typo does not
                // become the passphrase every backup silently uses.
                showSetPassphraseDialog(
                    onConfirmed = { settings.encryptionEnabled = true; refresh() },
                    onCancelled = { encryptionSwitch.isChecked = false },
                )
            } else if (!checked) {
                settings.encryptionEnabled = false
            }
        }
        // Keep background work matching the settings as they stand.
        BackupScheduler.sync(this)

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
            lastText.text = resources.getQuantityString(
                R.plurals.backup_last_done,
                settings.lastBackupFileCount,
                formatWhen(settings.lastBackupAtMillis),
                settings.lastBackupWhere ?: "",
                settings.lastBackupFileCount,
                formatBytes(settings.lastBackupSizeBytes),
            )
        }
        findViewById<TextView>(R.id.keepValueText).text =
            resources.getQuantityString(R.plurals.backup_keep_value, settings.keepCount, settings.keepCount)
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
        val problem = settings.lastBackupProblem
        val problemText = findViewById<TextView>(R.id.lastProblemText)
        problemText.visibility = if (problem == null) View.GONE else View.VISIBLE
        if (problem != null) {
            problemText.text = getString(R.string.backup_problem_last, problem)
        }
        val driveStatus = BackupManager.driveStatus(this)
        findViewById<TextView>(R.id.driveText).text = getString(
            when (driveStatus) {
                BackupManager.DriveStatus.READY -> R.string.backup_drive_ready
                BackupManager.DriveStatus.NOT_SIGNED_IN -> R.string.backup_drive_not_signed_in
                BackupManager.DriveStatus.UNAVAILABLE -> R.string.backup_drive_unavailable
            }
        )
        findViewById<Button>(R.id.driveSignInButton).visibility =
            if (driveStatus == BackupManager.DriveStatus.NOT_SIGNED_IN) View.VISIBLE else View.GONE
        findViewById<Button>(R.id.driveSignOutButton).visibility =
            if (driveStatus == BackupManager.DriveStatus.READY) View.VISIBLE else View.GONE
        if (driveStatus == BackupManager.DriveStatus.READY) {
            // Masked account label, fetched off the main thread; the
            // plain "Signed in" text above stands until it answers.
            val appContext = applicationContext
            Thread {
                val masked = try { DriveAuth.signedInAccount(appContext) } catch (e: Exception) { null }
                if (masked != null) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            findViewById<TextView>(R.id.driveText).text =
                                getString(R.string.backup_drive_signed_in_as, masked)
                        }
                    }
                }
            }.apply { isDaemon = true; name = "darrencode-drive-account" }.start()
        }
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
        if (settings.encryptionEnabled) {
            showPassphraseDialog(
                titleRes = R.string.backup_passphrase_backup_title,
                descRes = R.string.backup_passphrase_backup_desc,
                onEntered = { passphrase -> runBackup(passphrase) },
            )
            return
        }
        runBackup(null)
    }

    private fun runBackup(passphrase: CharArray?) {
        setBusy(true, getString(R.string.backup_working))
        val appContext = applicationContext
        Thread {
            val outcome = BackupManager.backupNow(appContext, passphrase)
            passphrase?.fill('\u0000')
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val message = when {
                    outcome.ok && outcome.problems.isEmpty() -> resources.getQuantityString(
                        R.plurals.backup_done,
                        outcome.fileCount,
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
            val bytes = try {
                BackupManager.newestLocalBackupBytes(appContext)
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
                if (bytes == null) {
                    setBusy(false, getString(R.string.backup_restore_none))
                } else {
                    inspectForRestore(bytes)
                }
            }
        }.apply { isDaemon = true; name = "darrencode-restore-inspect" }.start()
    }

    /** Encrypted archives ask for the passphrase before anything is read. */
    private fun inspectForRestore(bytes: ByteArray) {
        if (!BackupArchive.isEncrypted(bytes)) {
            inspectBytesForRestore(bytes, null)
            return
        }
        showPassphraseDialog(
            titleRes = R.string.backup_passphrase_restore_title,
            descRes = R.string.backup_passphrase_restore_desc,
            onEntered = { passphrase -> inspectBytesForRestore(bytes, passphrase) },
        )
    }

    private fun inspectBytesForRestore(bytes: ByteArray, passphrase: CharArray?) {
        setBusy(true, getString(R.string.backup_working))
        Thread {
            try {
                val inspection = BackupArchive.inspectBytes(bytes, passphrase)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    setBusy(false)
                    showRestoreSummary(inspection)
                }
            } catch (e: BackupArchive.WrongPassphraseException) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        setBusy(false, getString(R.string.backup_passphrase_wrong))
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        setBusy(false, getString(R.string.backup_restore_failed, e.message ?: ""))
                    }
                }
            } finally {
                passphrase?.fill('\u0000')
            }
        }.apply { isDaemon = true; name = "darrencode-restore-open" }.start()
    }

    private fun restoreFromDrive() {
        if (busy) return
        setBusy(true, getString(R.string.backup_working))
        val appContext = applicationContext
        Thread {
            try {
                val bytes = BackupManager.downloadNewestFromDrive(appContext)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    setBusy(false)
                    inspectForRestore(bytes)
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
                    resources.getQuantityString(
                        R.plurals.backup_restore_summary,
                        writes,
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
                    setBusy(false, resources.getQuantityString(R.plurals.backup_restore_done, result.restored, result.restored))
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

    private fun passphraseField(hintRes: Int): EditText = EditText(this).apply {
        hint = getString(hintRes)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        setSingleLine(true)
    }

    private fun showPassphraseDialog(titleRes: Int, descRes: Int, onEntered: (CharArray) -> Unit) {
        val field = passphraseField(R.string.backup_passphrase_hint)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
            addView(field)
        }
        AlertDialog.Builder(this)
            .setTitle(titleRes)
            .setMessage(descRes)
            .setView(container)
            .setNegativeButton(R.string.backup_restore_cancel, null)
            .setPositiveButton(R.string.backup_restore_confirm) { _, _ ->
                onEntered(field.text.toString().toCharArray())
            }
            .show()
    }

    private fun showSetPassphraseDialog(onConfirmed: () -> Unit, onCancelled: () -> Unit) {
        val first = passphraseField(R.string.backup_passphrase_hint)
        val second = passphraseField(R.string.backup_passphrase_confirm_hint)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
            addView(first)
            addView(second)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.backup_encryption_set_title)
            .setMessage(R.string.backup_encryption_set_desc)
            .setView(container)
            .setNegativeButton(R.string.backup_restore_cancel) { _, _ -> onCancelled() }
            .setOnCancelListener { onCancelled() }
            .setPositiveButton(R.string.backup_restore_confirm, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val a = first.text.toString()
                val b = second.text.toString()
                when {
                    a.length < 8 -> first.error = getString(R.string.backup_passphrase_too_short)
                    a != b -> second.error = getString(R.string.backup_passphrase_mismatch)
                    else -> {
                        dialog.dismiss()
                        onConfirmed()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun signInToDrive() {
        if (busy) return
        val begun = DriveAuth.beginSignIn(this)
        val intent = begun.getOrNull()
        if (intent == null) {
            setBusy(false, getString(
                R.string.backup_drive_sign_in_failed,
                begun.exceptionOrNull()?.message ?: "",
            ))
            return
        }
        setBusy(true, getString(R.string.backup_drive_signing_in))
        try {
            startActivity(intent)
        } catch (e: Exception) {
            DriveAuth.cancelSignIn()
            setBusy(false, getString(R.string.backup_drive_sign_in_failed, e.message ?: ""))
            return
        }
        val appContext = applicationContext
        Thread {
            val result = DriveAuth.awaitSignIn(appContext)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (result.isSuccess) {
                    setBusy(false)
                    refresh()
                } else {
                    setBusy(false, getString(
                        R.string.backup_drive_sign_in_failed,
                        result.exceptionOrNull()?.message ?: "",
                    ))
                }
            }
        }.apply { isDaemon = true; name = "darrencode-drive-signin" }.start()
    }

    private fun signOutOfDrive() {
        if (busy) return
        setBusy(true, getString(R.string.backup_working))
        val appContext = applicationContext
        Thread {
            try { DriveAuth.signOut(appContext) } catch (e: Exception) {
                Logger.w(tag, "Drive sign-out failed: ${e.javaClass.simpleName}")
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                setBusy(false, getString(R.string.backup_drive_signed_out))
                refresh()
            }
        }.apply { isDaemon = true; name = "darrencode-drive-signout" }.start()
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
