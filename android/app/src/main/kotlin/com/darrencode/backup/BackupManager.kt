package com.darrencode.backup

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import com.darrencode.BuildConfig
import com.darrencode.util.Environment
import com.darrencode.util.Logger
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Moves backup archives between [BackupArchive] and the two destinations.
 *
 * Local: a folder the user picked through SAF. DocumentsContract is used
 * directly rather than through `SafStorageManager`, because that class
 * exists for workspace folders: its `persistPermission` also adds the
 * folder to Open Recent, and a backup folder is not a workspace. The
 * persistable grant itself is taken the same way.
 *
 * Cloud: Google Drive, signed in natively from the Backup screen
 * ([DriveAuth], loopback PKCE reusing the bundled OAuth client). The
 * upload and download still run through the bundled `drive_sync.py`
 * with the bundled interpreter, pointing at the separate
 * "DarrenCode Backups" folder so app backups never mix with the
 * StyxRoom "DarrenCode SuperHive" folder. When the script, the
 * interpreter or the sign-in is missing, the result says so in plain
 * words instead of failing silently.
 *
 * Every function here does disk or network work; call from a background
 * thread.
 */
object BackupManager {

    private const val TAG = "BackupManager"

    /** The Drive folder for app backups. Not the StyxRoom folder. */
    const val DRIVE_FOLDER_NAME = "DarrenCode Backups"

    private const val DRIVE_TIMEOUT_SECONDS = 180L

    data class BackupOutcome(
        val ok: Boolean,
        /** Plain-word destinations that received the backup, e.g. "This phone folder". */
        val where: List<String>,
        val fileCount: Int,
        val sizeBytes: Long,
        /** Plain-word problems, one per destination that failed. */
        val problems: List<String>,
    )

    data class LocalBackup(
        val name: String,
        val uri: Uri,
        val sizeBytes: Long,
        val lastModifiedMillis: Long,
    )

    enum class DriveStatus {
        /** Script and sign-in both present; a backup can be attempted. */
        READY,

        /** The Drive scripts are there but nobody has signed in yet. */
        NOT_SIGNED_IN,

        /** The bundled extension or interpreter is not on this install. */
        UNAVAILABLE,
    }

    fun homeDir(context: Context): File = File(Environment.getHomeDir(context))

    // -- Backup -----------------------------------------------------------------

    /**
     * Builds one archive and sends it to the configured destination(s).
     * A destination that fails does not stop the other, and the outcome
     * names both halves honestly.
     */
    fun backupNow(context: Context, passphrase: CharArray? = null): BackupOutcome {
        val settings = BackupSettings(context)
        val now = System.currentTimeMillis()
        if (settings.encryptionEnabled && passphrase == null) {
            // The passphrase is never stored, so nobody can encrypt on
            // the user's behalf. Refusing beats silently writing a
            // plain archive the user believes is encrypted.
            val problem = "Encrypted backup needs your passphrase. Open Backup and tap Back up now."
            settings.recordProblem(problem)
            return BackupOutcome(false, emptyList(), 0, 0, listOf(problem))
        }
        val (manifest, bytes) = try {
            BackupArchive.createBytes(homeDir(context), BuildConfig.VERSION_NAME, now, passphrase)
        } catch (e: IOException) {
            settings.recordProblem(e.message ?: "Backup failed")
            return BackupOutcome(false, emptyList(), 0, 0, listOf(e.message ?: "Backup failed"))
        }
        val name = BackupArchive.archiveName(now) + if (passphrase != null) ".enc" else ""
        val where = mutableListOf<String>()
        val problems = mutableListOf<String>()

        if (settings.destination != BackupDestination.CLOUD) {
            try {
                writeLocalBackup(context, name, bytes)
                pruneLocalBackups(context, settings.keepCount)
                where += "This phone folder"
            } catch (e: Exception) {
                problems += "This phone folder: ${e.message ?: "could not write the backup"}"
            }
        }
        if (settings.destination != BackupDestination.LOCAL) {
            try {
                uploadToDrive(context, name, bytes)
                where += "Google Drive"
            } catch (e: Exception) {
                problems += "Google Drive: ${e.message ?: "upload failed"}"
            }
        }
        if (where.isNotEmpty()) {
            settings.recordBackup(now, where.joinToString(" and "), manifest.files.size, bytes.size.toLong())
        }
        if (problems.isNotEmpty()) {
            settings.recordProblem(problems.joinToString(" "))
        }
        Logger.i(TAG, "Backup finished: ${where.size} destination(s), ${problems.size} problem(s)")
        return BackupOutcome(where.isNotEmpty(), where, manifest.files.size, bytes.size.toLong(), problems)
    }

    /**
     * The check-on-launch fallback. Background scheduling runs through
     * WorkManager (BackupScheduler); this stays for the case where the
     * system defers background work past its due time. Called from
     * SplashActivity after setup; returns at once and does any due
     * backup on a daemon thread so launch never waits on it.
     */
    fun maybeBackupOnLaunch(context: Context) {
        val appContext = context.applicationContext
        val settings = BackupSettings(appContext)
        if (settings.schedule == BackupSchedule.MANUAL) return
        // Encrypted backups need the passphrase typed by hand; a launch
        // check cannot supply it and must not record a problem each time.
        if (settings.encryptionEnabled) return
        // Nothing to back up to yet: no folder picked and Drive not signed
        // in. Staying quiet beats an error on every launch; the Backup
        // screen shows the state.
        val localReady = settings.localFolderUri != null
        val cloudReady = driveStatus(appContext) == DriveStatus.READY
        val destinationReady = when (settings.destination) {
            BackupDestination.LOCAL -> localReady
            BackupDestination.CLOUD -> cloudReady
            BackupDestination.BOTH -> localReady || cloudReady
        }
        if (!destinationReady) return
        val due = backupDueOnLaunch(
            schedule = settings.schedule,
            lastBackupAtMillis = settings.lastBackupAtMillis,
            newestSettingsMtimeMillis = newestSettingsMtime(homeDir(appContext)),
            nowMillis = System.currentTimeMillis(),
        )
        if (!due) return
        Thread {
            try {
                backupNow(appContext)
            } catch (e: Exception) {
                Logger.w(TAG, "Scheduled backup failed: ${e.javaClass.simpleName}")
            }
        }.apply { isDaemon = true; name = "darrencode-backup" }.start()
    }

    /** The newest mtime among the settings files the on-change schedule watches. */
    internal fun newestSettingsMtime(home: File): Long {
        val watched = listOf(
            ".darrencode/data/Machine/settings.json",
            ".darrencode/User/settings.json",
            ".darrencode/User/keybindings.json",
            ".claude/settings.json",
            ".hermes/config.yaml",
        )
        return watched.maxOfOrNull { File(home, it).lastModified() } ?: 0L
    }

    // -- Local folder (SAF) -------------------------------------------------------

    /**
     * Takes the persistable grant for a picked folder and remembers it.
     * Deliberately not `SafStorageManager.persistPermission`: that also
     * records the folder as a recent workspace, which a backup folder is
     * not. Returns the folder's display name.
     */
    fun rememberLocalFolder(context: Context, treeUri: Uri): String? {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        context.contentResolver.takePersistableUriPermission(treeUri, flags)
        val name = queryDisplayName(context, treeUri)
        val settings = BackupSettings(context)
        settings.localFolderUri = treeUri.toString()
        settings.localFolderName = name
        return name
    }

    private fun localTreeUri(context: Context): Uri {
        val stored = BackupSettings(context).localFolderUri
            ?: throw IOException("No backup folder chosen yet")
        return stored.toUri()
    }

    private fun writeLocalBackup(context: Context, name: String, bytes: ByteArray) {
        val treeUri = localTreeUri(context)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri, DocumentsContract.getTreeDocumentId(treeUri)
        )
        // A same-second backup would collide; the provider renames on
        // create, and the renamed copy still sorts and prunes by name.
        val documentUri = DocumentsContract.createDocument(
            context.contentResolver, parentUri, "application/gzip", name
        ) ?: throw IOException("The folder would not accept a new file")
        context.contentResolver.openOutputStream(documentUri, "wt")?.use { it.write(bytes) }
            ?: throw IOException("The backup file could not be opened for writing")
    }

    /** Backups in the picked folder, newest first. Empty when none chosen. */
    fun findLocalBackups(context: Context): List<LocalBackup> {
        val stored = BackupSettings(context).localFolderUri ?: return emptyList()
        val treeUri = stored.toUri()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            treeUri, DocumentsContract.getTreeDocumentId(treeUri)
        )
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val backups = mutableListOf<LocalBackup>()
        context.contentResolver.query(childrenUri, columns, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(1) ?: continue
                if (!BackupArchive.isArchiveName(name)) continue
                backups += LocalBackup(
                    name = name,
                    uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(0)),
                    sizeBytes = if (cursor.isNull(2)) 0 else cursor.getLong(2),
                    lastModifiedMillis = if (cursor.isNull(3)) 0 else cursor.getLong(3),
                )
            }
        }
        return backups.sortedByDescending { it.name }
    }

    private fun pruneLocalBackups(context: Context, keep: Int) {
        val backups = findLocalBackups(context)
        val doomed = BackupArchive.backupsToPrune(backups.map { it.name }, keep).toSet()
        for (backup in backups.filter { it.name in doomed }) {
            try {
                DocumentsContract.deleteDocument(context.contentResolver, backup.uri)
            } catch (e: Exception) {
                Logger.w(TAG, "Could not prune an old backup: ${e.javaClass.simpleName}")
            }
        }
    }

    fun readLocalBackup(context: Context, backup: LocalBackup): ByteArray =
        context.contentResolver.openInputStream(backup.uri)?.use { it.readBytes() }
            ?: throw IOException("The backup file could not be opened")

    /** The newest local backup, inspected, for the restore offer. Null when none. */
    fun inspectNewestLocalBackup(
        context: Context,
        passphrase: CharArray? = null,
    ): BackupArchive.Inspection? {
        val bytes = newestLocalBackupBytes(context) ?: return null
        return BackupArchive.inspectBytes(bytes, passphrase)
    }

    /** Raw bytes of the newest local backup, so the UI can ask for a passphrase first. */
    fun newestLocalBackupBytes(context: Context): ByteArray? {
        val newest = findLocalBackups(context).firstOrNull() ?: return null
        return readLocalBackup(context, newest)
    }

    private fun queryDisplayName(context: Context, treeUri: Uri): String? {
        val documentUri = DocumentsContract.buildDocumentUriUsingTree(
            treeUri, DocumentsContract.getTreeDocumentId(treeUri)
        )
        context.contentResolver.query(
            documentUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) return cursor.getString(0)
        }
        return null
    }

    // -- Google Drive, through the existing Python scripts -------------------------

    fun driveStatus(context: Context): DriveStatus {
        if (driveScript(context) == null || pythonInterpreter(context) == null) {
            return DriveStatus.UNAVAILABLE
        }
        // Existence only. The credentials file holds a refresh token; this
        // code never opens it, the script does.
        val credentials = File(homeDir(context), ".config/darrencode/drive-credentials.json")
        return if (credentials.isFile) DriveStatus.READY else DriveStatus.NOT_SIGNED_IN
    }

    /** The bundled StyxRoom extension's drive_sync.py, once unpacked. */
    private fun driveScript(context: Context): File? {
        val extensionsDir = File(Environment.getExtensionsDir(context))
        val candidates = extensionsDir.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith("darrencode.darrencode-superhive") }
            ?.sortedByDescending { it.name }
            ?: return null
        for (dir in candidates) {
            val script = File(dir, "scripts/drive_sync.py")
            if (script.isFile) return script
        }
        return null
    }

    /** The bundled interpreter, in the one directory this app may exec from. */
    private fun pythonInterpreter(context: Context): File? {
        val interpreter = File(context.applicationInfo.nativeLibraryDir, "libpython.so")
        return interpreter.takeIf { it.exists() }
    }

    private fun uploadToDrive(context: Context, name: String, bytes: ByteArray) {
        val temp = File(context.cacheDir, name)
        try {
            temp.writeBytes(bytes)
            runDriveScript(context, listOf("upload", "--archive", temp.absolutePath, "--name", name))
        } finally {
            temp.delete()
        }
    }

    /** Downloads the newest Drive backup and returns its bytes. */
    fun downloadNewestFromDrive(context: Context): ByteArray {
        val temp = File(context.cacheDir, "darrencode-backup-restore.bin")
        try {
            runDriveScript(context, listOf("download", "--out", temp.absolutePath))
            if (!temp.isFile) throw IOException("Drive returned no backup")
            return temp.readBytes()
        } finally {
            temp.delete()
        }
    }

    private fun runDriveScript(context: Context, args: List<String>) {
        when (driveStatus(context)) {
            DriveStatus.UNAVAILABLE ->
                throw IOException("Drive backup is not available on this install")
            DriveStatus.NOT_SIGNED_IN ->
                throw IOException("Google Drive is not signed in yet")
            DriveStatus.READY -> Unit
        }
        val script = driveScript(context) ?: throw IOException("Drive backup is not available")
        val python = pythonInterpreter(context) ?: throw IOException("Drive backup is not available")
        val command = listOf(python.absolutePath, script.absolutePath) + args +
            listOf("--folder-name", DRIVE_FOLDER_NAME)
        val process = ProcessBuilder(command).apply {
            environment()["HOME"] = homeDir(context).absolutePath
            environment()["PYTHONHOME"] = "${context.filesDir}/usr"
            environment()["LD_LIBRARY_PATH"] =
                "${context.applicationInfo.nativeLibraryDir}:${context.filesDir}/usr/lib"
            redirectErrorStream(true)
        }.start()
        val output = StringBuilder()
        val drain = Thread {
            try {
                process.inputStream.bufferedReader().forEachLine { line ->
                    synchronized(output) { if (output.length < 8192) output.appendLine(line) }
                }
            } catch (e: IOException) {
                // The process ended; the exit code below is the answer.
            }
        }.apply { isDaemon = true }
        drain.start()
        if (!process.waitFor(DRIVE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw IOException("Google Drive took too long to answer")
        }
        drain.join(2000)
        if (process.exitValue() != 0) {
            // The script prints plain-word errors and never prints a token.
            val detail = synchronized(output) { output.toString().trim().lines().lastOrNull() }
            throw IOException(detail?.removePrefix("error: ") ?: "Drive backup failed")
        }
    }
}
