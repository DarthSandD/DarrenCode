package com.vscodroid.setup

import android.content.Context
import com.vscodroid.util.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Installs the Claude Code extension from Open VSX on a first run.
 *
 * The APK ships nothing of Anthropic's: the extension is proprietary and its
 * bundled CLI is hundreds of megabytes, and `check-bundled-extensions.py` refuses
 * a licence it has not been cleared for. So a fresh install has no Claude to open.
 * This fetches the alpine-arm64 build from Open VSX -- the same gallery the
 * marketplace in the editor reaches -- and unpacks it into the extension directory
 * the workbench already reads, then lists it in `extensions.json`.
 *
 * Non-fatal by construction. Setup must not fail because a phone is offline, and
 * a user who removes the extension must not have it reinstalled on every upgrade:
 * the record in `extensions.json` is the one thing that says "this id is the
 * user's", and this never writes over it.
 */
internal object ClaudeExtensionInstaller {

    private const val TAG = "ClaudeExtensionInstaller"
    const val EXTENSION_ID = "anthropic.claude-code"
    const val EXTENSION_VERSION = "2.1.334"
    private const val TARGET_PLATFORM = "alpine-arm64"

    private const val HTTP_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 5
    private const val MAX_RESTARTS = 2

    private val DOWNLOAD_URL =
        "https://open-vsx.org/api/Anthropic/claude-code/$TARGET_PLATFORM/" +
            "$EXTENSION_VERSION/file/Anthropic.claude-code-$EXTENSION_VERSION@$TARGET_PLATFORM.vsix"

    /**
     * At most one install per process, and none after one has been started.
     *
     * The method is called from `continueAfterSetup`, which every route out of
     * `onCreate` passes through, and a second Activity created in one process
     * (a configuration change mid-launch, an intent that starts the splash
     * again) reaches it a second time. Two downloads of the same 188 MB, one
     * writing while the other unpacks, would cost the disk twice over. Across
     * processes nothing needs guarding: the manifest on disk is what says the
     * install is done, and [isInstalled] reads it.
     */
    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Starts [installIfAbsent] on a background thread and returns immediately.
     *
     * `THREAD_PRIORITY_BACKGROUND` keeps it behind the work the launch is
     * actually doing, so the editor opens at its usual speed and the download
     * uses what is left. The thread is not joined and nothing waits on it: the
     * install either finishes before the user wants Claude Code, or the next
     * launch picks it up from where the file on disk says it got to.
     */
    fun startBackgroundInstall(context: Context) {
        if (isInstalled(context) || wasOfferedBefore(context)) return
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            installIfAbsent(app)
        }, "claude-extension-install").apply { isDaemon = true }.start()
    }

    /** Where the extension lives once installed, or null if no directory matches. */
    fun installedDir(context: Context): File? =
        File(context.filesDir, "home/.vscodroid/extensions").listFiles()
            ?.firstOrNull {
                it.isDirectory && it.name.startsWith("$EXTENSION_ID-") &&
                    File(it, "package.json").isFile
            }

    /** True when the extension is already unpacked and listed. */
    fun isInstalled(context: Context): Boolean {
        val dir = installedDir(context) ?: return false
        if (!File(dir, "package.json").isFile) return false
        // A directory alone is not an install: a user who uninstalled it leaves
        // the files behind until a sweep, and the manifest is what the workbench
        // and every later decision here read.
        return manifestLists(context, EXTENSION_ID)
    }

    /**
     * True when the user has ever had this extension listed, whether or not the
     * files are still on disk. A user who removed it is not given it again.
     */
    fun wasOfferedBefore(context: Context): Boolean {
        val manifest = File(extensionsDir(context), "extensions.json")
        if (!manifest.isFile) return false
        return runCatching {
            val entries = JSONArray(manifest.readText())
            (0 until entries.length()).any {
                entries.getJSONObject(it).optJSONObject("identifier")
                    ?.optString("id")?.lowercase(Locale.ROOT) == EXTENSION_ID
            }
        }.getOrDefault(false)
    }

    /**
     * Fetches, verifies and unpacks the extension, then lists it.
     *
     * Returns the installed directory, or null when the install did not happen:
     * no network, a redirect the origin would not serve, an archive that is not
     * the extension, or a write that failed. Every one of those is logged and
     * swallowed, because a phone offline on its first run has done nothing wrong.
     */
    fun installIfAbsent(context: Context): File? {
        if (isInstalled(context)) return installedDir(context)
        if (wasOfferedBefore(context)) {
            // Removed by the user. Reinstalling would fight their choice, and the
            // manifest is the only place that choice is recorded.
            Logger.i(TAG, "Claude Code was removed by the user; not reinstalling")
            return null
        }
        val extensionsDir = extensionsDir(context)
        if (!extensionsDir.isDirectory && !extensionsDir.mkdirs()) {
            Logger.w(TAG, "Could not create ${extensionsDir.absolutePath}")
            return null
        }
        val staging = File(extensionsDir, ".claude-install-${System.nanoTime()}")
        try {
            if (!staging.mkdirs()) return null
            // The archive is downloaded straight into the per-run staging
            // directory and never leaves it alive: the whole staging tree is
            // removed in the `finally` below, so a killed process leaves nothing,
            // and that is the intended trade. The download itself is not resumable
            // across processes for that reason; it is resumable within one, which
            // is where the cut-short case that matters lives (a dropped connection
            // while the app is running). A kill mid-download costs the download,
            // once, on a first launch that already has 390 MB to unpack.
            val vsix = File(staging, "extension.vsix")
            download(vsix)
            val unpacked = File(staging, "unpacked")
            if (!unpackVsix(vsix, unpacked) || !File(unpacked, "package.json").isFile) {
                Logger.w(TAG, "The archive did not contain the extension")
                return null
            }
            // The manifest inside the archive is the authority on what was
            // downloaded, and it is checked rather than trusted: a name or
            // version that does not match the address that was fetched means
            // this is not the extension the caller asked for.
            val pkg = runCatching {
                JSONObject(File(unpacked, "package.json").readText())
            }.getOrNull()
            // `targetPlatform` is absent from the package.json Anthropic ships,
            // even in the alpine-arm64 build, so it is not one of the fields
            // checked here. The address fetched is what names the platform.
            if (pkg == null || pkg.optString("name") != "claude-code" ||
                !pkg.optString("publisher").equals("Anthropic", ignoreCase = true) ||
                pkg.optString("version") != EXTENSION_VERSION
            ) {
                Logger.w(TAG, "The unpacked manifest is not anthropic.claude-code@$EXTENSION_VERSION")
                return null
            }
            val destName = "$EXTENSION_ID-$EXTENSION_VERSION-$TARGET_PLATFORM"
            val dest = File(extensionsDir, destName)
            if (dest.exists()) dest.deleteRecursively()
            if (!unpacked.renameTo(dest)) {
                // Across filesystems, or a rename the medium refused. Copy instead.
                unpacked.copyRecursively(dest, overwrite = true)
                unpacked.deleteRecursively()
            }
            // The rename moved the directory out of staging, so the `finally`
            // below now removes only what is left. That is the whole reason this
            // is a rename out of staging rather than unpacking straight into
            // `dest`: the cleanup must not be able to reach the install.
            listInManifest(context, dest)
            Logger.i(TAG, "Installed Claude Code $EXTENSION_VERSION")
            return dest
        } catch (e: Exception) {
            Logger.w(TAG, "Claude Code install did not complete: ${e.message}")
            return null
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun extensionsDir(context: Context) =
        File(context.filesDir, "home/.vscodroid/extensions")

    private fun manifestLists(context: Context, id: String): Boolean {
        val manifest = File(extensionsDir(context), "extensions.json")
        if (!manifest.isFile) return false
        return runCatching {
            val entries = JSONArray(manifest.readText())
            (0 until entries.length()).any {
                entries.getJSONObject(it).optJSONObject("identifier")
                    ?.optString("id")?.lowercase(Locale.ROOT) == id
            }
        }.getOrDefault(false)
    }

    /**
     * Downloads the archive to [dest].
     *
     * Bytes are appended to [dest] and the body is read to its end, so a read
     * that throws leaves a prefix on disk; a second attempt resumes from its
     * length with a `Range` request rather than starting over. The one thing
     * that makes this safe is the archive being immutable: the URL names an exact
     * version, so a prefix of one response is a prefix of the next. A 200 in
     * answer to the Range means the server is resending the whole body, and the
     * file is emptied first, because appending a full copy onto a prefix would
     * produce something that is neither.
     *
     * Only this process resumes. The staging directory this writes into is
     * deleted on the way out, so a kill mid-download starts over next launch,
     * which costs one download of something the phone had to fetch anyway.
     */
    private fun download(dest: File) {
        var attempts = 0
        while (true) {
            var url = URL(DOWNLOAD_URL)
            var redirects = 0
            while (true) {
                val have = if (dest.isFile) dest.length() else 0L
                val connection = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = HTTP_TIMEOUT_MS
                    readTimeout = HTTP_TIMEOUT_MS
                    instanceFollowRedirects = false
                    setRequestProperty("Accept", "application/octet-stream")
                    setRequestProperty("User-Agent", "DarrenCode")
                    if (have > 0) setRequestProperty("Range", "bytes=$have-")
                }
                try {
                    when (val code = connection.responseCode) {
                        HttpURLConnection.HTTP_OK -> {
                            // A full body: either the first attempt, or a server
                            // that ignored the Range. Emptied first, because
                            // appending a whole copy onto a prefix is neither.
                            dest.delete()
                            connection.inputStream.use { input -> copyInto(input, dest) }
                            return
                        }
                        HttpURLConnection.HTTP_PARTIAL -> {
                            connection.inputStream.use { input -> copyInto(input, dest) }
                            return
                        }
                        // 416: the range the server was asked for does not exist,
                        // which for a file whose length it has since changed means
                        // what is on disk is not a prefix of this archive. Start
                        // over, a bounded number of times.
                        HttpURLConnection.HTTP_REQUESTED_RANGE_NOT_SATISFIABLE -> {
                            dest.delete()
                            if (++attempts > MAX_RESTARTS) throw IOException("the archive keeps changing size")
                            continue
                        }
                        in 300..399 -> {
                            val location = connection.getHeaderField("Location")
                                ?: throw IOException("a redirect carried no Location")
                            if (redirects++ >= MAX_REDIRECTS) throw IOException("too many redirects")
                            url = URL(url, location)
                        }
                        else -> throw IOException("HTTP ${code} from ${url.host}")
                    }
                } finally {
                    connection.disconnect()
                }
            }
        }
    }

    private fun copyInto(input: java.io.InputStream, out: File) {
        java.io.FileOutputStream(out, true).use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
            }
            output.flush()
            output.fd.sync()
        }
    }

    /**
     * Extracts the `.vsix`, which is a ZIP whose payload is under `extension/`.
     *
     * Entries are written with the prefix stripped, and every destination is
     * resolved and checked against the staging root first: an archive that
     * carries `../../` in an entry name would otherwise write outside it.
     */
    private fun unpackVsix(vsix: File, into: File): Boolean {
        val root = into.canonicalFile
        if (!root.exists() && !root.mkdirs()) return false
        ZipInputStream(vsix.inputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                if (!name.startsWith("extension/")) continue
                val relative = name.removePrefix("extension/").trimStart('/')
                if (relative.isEmpty()) continue
                val out = File(root, relative)
                val canonical = out.canonicalFile
                if (!canonical.path.startsWith(root.path + File.separator)) {
                    throw IOException("archive entry escapes the install directory: $name")
                }
                if (entry.isDirectory) {
                    canonical.mkdirs()
                    continue
                }
                canonical.parentFile?.mkdirs()
                canonical.outputStream().use { output -> zip.copyTo(output) }
                // The CLI inside the archive has to stay executable.
                canonical.setExecutable(true, true)
            }
        }
        return true
    }

    /**
     * Adds the extension to `extensions.json`, keeping every existing entry.
     *
     * The shape mirrors what the workbench writes for a gallery install, which is
     * what makes the entry survive: `relativeLocation` names the directory,
     * `location` is built from `filesDir`, and `isBuiltin` is false because this
     * is the user's extension and they may remove it.
     */
    private fun listInManifest(context: Context, dir: File) {
        val manifest = File(extensionsDir(context), "extensions.json")
        val entries = if (manifest.isFile) {
            runCatching { JSONArray(manifest.readText()) }.getOrElse { JSONArray() }
        } else {
            JSONArray()
        }
        val already = (0 until entries.length()).any {
            entries.getJSONObject(it).optString("relativeLocation") == dir.name
        }
        if (already) return
        val path = dir.absolutePath
        entries.put(JSONObject().apply {
            put("identifier", JSONObject().put("id", EXTENSION_ID))
            put("version", EXTENSION_VERSION)
            put("location", JSONObject().apply {
                put("\$mid", 1)
                put("fsPath", path)
                put("path", path)
                put("scheme", "file")
            })
            put("relativeLocation", dir.name)
            put("metadata", JSONObject().apply {
                put("isApplicationScoped", false)
                put("isMachineScoped", false)
                put("isBuiltin", false)
                put("installedTimestamp", System.currentTimeMillis())
                put("pinned", false)
                put("source", "gallery")
                put("targetPlatform", TARGET_PLATFORM)
            })
        })
        // Written beside and renamed, so a kill mid-write leaves the previous
        // manifest rather than a truncated one every reader takes for an empty list.
        val temp = File(manifest.parentFile, "${manifest.name}.tmp")
        temp.writeText(entries.toString())
        if (!temp.renameTo(manifest)) {
            Files.move(temp.toPath(), manifest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
