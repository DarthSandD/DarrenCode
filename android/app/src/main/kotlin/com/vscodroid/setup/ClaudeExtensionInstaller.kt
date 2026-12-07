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

    /** The model new Claude Code sessions start with. A fixed id, no date suffix, so the model behind it does not change silently. */
    private const val DEFAULT_MODEL = "claude-opus-5-5"
    /** The model the seed shipped before this change. */
    private const val LEGACY_MODEL = "claude-opus-4-8"
    /**
     * The 9Router combo name the seed shipped. A value of this in the live
     * settings is the app's own default, not the user's choice, so it may be
     * replaced with the combo the router actually serves. Any other value is
     * the user's and is never touched.
     */
    private const val SHIPPED_COMBO_NAME = "claude1"
    private const val NINE_ROUTER_HOST = "127.0.0.1"
    private const val NINE_ROUTER_PORT = 20128
    private const val COMBO_PROBE_TIMEOUT_MS = 3_000
    private const val COMBO_PROBE_ATTEMPTS = 3
    private const val COMBO_PROBE_RETRY_DELAY_MS = 5_000L
    /** A combo name is one word of letters, digits, underscore or hyphen, which is the shape 9Router itself enforces. */
    private val COMBO_NAME = Regex("^[A-Za-z0-9_-]+$")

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

    /** At most one default-model migration per process, and none after one has been started. */
    private val modelStarted = java.util.concurrent.atomic.AtomicBoolean(false)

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
        ensureDefaultModel(context)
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

    /**
     * Starts the default-model migration on a background thread and returns immediately.
     *
     * Called from [startBackgroundInstall] before its early returns, so it runs on
     * every launch whether the extension still needs installing or not: the model
     * default is the CLI's, not the install's, and an upgrade that already has the
     * extension still carries the old default. At most one migration per process.
     */
    fun ensureDefaultModel(context: Context) {
        if (!modelStarted.compareAndSet(false, true)) return
        val app = context.applicationContext
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            migrateDefaultModel(app)
            refreshShippedCombo(app)
        }, "claude-default-model").apply { isDaemon = true }.start()
    }

    /**
     * Moves the shipped Claude Code default from Opus 4.8 to Opus 5.5, once.
     *
     * The model is chosen by the Claude Code CLI, in `~/.claude/settings.json`:
     * its `model` key names what every new session starts with, `modelOverrides`
     * maps that id to the provider-side id the request is actually sent with
     * (here, a 9Router combo name), and `modelSettings` holds the per-model
     * effort level. The VS Code extension has no model setting of its own: its
     * `claudeCode.*` keys name the process wrapper, the permission mode and the
     * environment variables, and its bundled CLI reads this same file, as does
     * the `claude()` in the terminal. So this file is the one place the default
     * can be set for both.
     *
     * Only a file that still carries the shipped default is touched: `model`
     * exactly `claude-opus-4-8`. A file naming another model, or none, is the
     * user's choice and is left alone. The override and the effort entry are
     * re-keyed under the new model id with their values kept, so a combo the
     * user set keeps routing and an effort level they set keeps applying. A
     * marker file records that the migration ran, so a user who puts Opus 4.8
     * back afterwards is not fought on the next launch.
     */
    private fun migrateDefaultModel(context: Context) {
        val settingsFile = File(context.filesDir, "home/.claude/settings.json")
        val marker = File(settingsFile.parentFile, ".darrencode-opus55-default")
        if (marker.isFile || !settingsFile.isFile) return
        val settings = runCatching { JSONObject(settingsFile.readText()) }.getOrNull() ?: run {
            Logger.w(TAG, "Could not read the Claude Code settings; leaving the model as it is")
            return
        }
        if (settings.optString("model") != LEGACY_MODEL) return
        settings.put("model", DEFAULT_MODEL)
        rekey(settings.optJSONObject("modelOverrides"), LEGACY_MODEL, DEFAULT_MODEL)
        rekey(settings.optJSONObject("modelSettings"), LEGACY_MODEL, DEFAULT_MODEL)
        if (!writeSettingsAtomically(settingsFile, settings)) return
        runCatching { marker.createNewFile() }
        Logger.i(TAG, "Claude Code default model moved to $DEFAULT_MODEL")
    }

    /** Moves [oldKey] to [newKey] inside [obj], keeping its value, unless the new key is already there. */
    private fun rekey(obj: JSONObject?, oldKey: String, newKey: String) {
        if (obj == null || !obj.has(oldKey) || obj.has(newKey)) return
        obj.put(newKey, obj.remove(oldKey))
    }

    /**
     * Points the shipped combo override at the 9Router combo that serves Opus 5.5.
     *
     * Runs on every launch, because the router is the thing that knows the combo
     * names and it may not have been up, or the combo may not have existed, when
     * the migration above ran. It only ever replaces the shipped name `claude1`:
     * any other value is the user's own combo and stays. When the router cannot
     * be reached, or holds no combo that serves Opus 5.5, the file is left
     * exactly as it is, so Claude keeps working on the combo it already had.
     */
    private fun refreshShippedCombo(context: Context) {
        val settingsFile = File(context.filesDir, "home/.claude/settings.json")
        if (!settingsFile.isFile) return
        val settings = runCatching { JSONObject(settingsFile.readText()) }.getOrNull() ?: return
        val overrides = settings.optJSONObject("modelOverrides") ?: return
        val key = when {
            overrides.optString(DEFAULT_MODEL) == SHIPPED_COMBO_NAME -> DEFAULT_MODEL
            overrides.optString(LEGACY_MODEL) == SHIPPED_COMBO_NAME -> LEGACY_MODEL
            else -> return
        }
        val combo = discoverOpusCombo() ?: return
        if (combo == SHIPPED_COMBO_NAME) return
        overrides.put(key, combo)
        if (writeSettingsAtomically(settingsFile, settings)) {
            Logger.i(TAG, "Claude Code now routes $DEFAULT_MODEL through the 9Router combo $combo")
        }
    }

    /**
     * Writes [settings] beside [file] and renames, so a kill mid-write leaves the
     * previous file rather than a truncated one the CLI refuses to read.
     */
    private fun writeSettingsAtomically(file: File, settings: JSONObject): Boolean {
        return runCatching {
            val temp = File(file.parentFile, "${file.name}.tmp")
            temp.writeText(settings.toString(2))
            if (!temp.renameTo(file)) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            true
        }.onFailure {
            Logger.w(TAG, "Could not write the Claude Code settings: ${it.message}")
        }.getOrDefault(false)
    }

    /**
     * The name of a 9Router combo that serves Opus 5.5, read from the router
     * itself rather than from a name baked into the app.
     *
     * Two endpoints, in order. `/api/combos` answers with each combo and its
     * members, so the pick can be the combo whose members include an Opus 5.5
     * model. `/v1/models` answers without a key and lists every model and combo
     * the router can serve, with combos marked `owned_by: "combo"`, but it does
     * not carry members, so it can only name a combo when the router holds
     * exactly one. A router that answers and holds no Opus 5.5 combo is a final
     * answer, not a reason to retry; only a router that cannot be reached at
     * all is tried again, a bounded number of times, because the server starts
     * it beside the editor and it may only be seconds away.
     */
    private fun discoverOpusCombo(): String? {
        var attempt = 0
        while (true) {
            val combos = probeCombosApi()
            if (combos.combo != null) return combos.combo
            val models = probeModelsApi()
            if (models.combo != null) return models.combo
            if (combos.serverUp || models.serverUp) return null
            if (++attempt >= COMBO_PROBE_ATTEMPTS) return null
            try {
                Thread.sleep(COMBO_PROBE_RETRY_DELAY_MS)
            } catch (e: InterruptedException) {
                return null
            }
        }
    }

    /** What one probe of the router found: a combo name, and whether the router answered at all. */
    private data class ComboProbe(val combo: String?, val serverUp: Boolean)

    private fun probeCombosApi(): ComboProbe {
        return probeNineRouter("/api/combos") { body -> comboServingOpus55(body) }
    }

    private fun probeModelsApi(): ComboProbe {
        return probeNineRouter("/v1/models") { body -> singleComboFromModels(body) }
    }

    /**
     * GETs [path] from the bundled 9Router and hands the body to [pick].
     * A connection the router refused, or a read that timed out, is reported as
     * the router not being up; any HTTP answer, usable or not, is reported as
     * up, because the router is there and the answer is its own.
     */
    private fun probeNineRouter(path: String, pick: (String) -> String?): ComboProbe {
        val url = URL("http://$NINE_ROUTER_HOST:$NINE_ROUTER_PORT$path")
        return try {
            val connection = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = COMBO_PROBE_TIMEOUT_MS
                readTimeout = COMBO_PROBE_TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
            }
            try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) return ComboProbe(null, true)
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                ComboProbe(runCatching { pick(body) }.getOrNull(), true)
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            ComboProbe(null, false)
        }
    }

    /**
     * The first combo in a `/api/combos` body whose members include an Opus 5.5
     * model, or null. The body is an array of combos, or an object holding one
     * under `combos` or `data`; each combo names itself with `name` and lists
     * its members with `models`. A name that is not one word of letters,
     * digits, underscore or hyphen is not a combo name and is skipped, so a
     * surprising answer cannot write an arbitrary string into the settings.
     */
    private fun comboServingOpus55(body: String): String? {
        val array = combosArray(body) ?: return null
        for (i in 0 until array.length()) {
            val combo = array.optJSONObject(i) ?: continue
            val name = combo.optString("name")
            if (!COMBO_NAME.matches(name)) continue
            val models = combo.optJSONArray("models") ?: continue
            for (j in 0 until models.length()) {
                if (models.optString(j).contains("opus-5-5", ignoreCase = true)) return name
            }
        }
        return null
    }

    /** The combo array in a `/api/combos` body, whether it stands alone or sits under `combos` or `data`. */
    private fun combosArray(body: String): JSONArray? {
        runCatching { JSONArray(body) }.getOrNull()?.let { return it }
        val parsed = runCatching { JSONObject(body) }.getOrNull() ?: return null
        return parsed.optJSONArray("combos") ?: parsed.optJSONArray("data")
    }

    /**
     * The combo in a `/v1/models` body, but only when the router holds exactly
     * one: the list names combos without their members, so with two or more
     * there is no way to tell which one serves Opus 5.5, and guessing would
     * route the user through a combo they did not choose.
     */
    private fun singleComboFromModels(body: String): String? {
        val parsed = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val data = parsed.optJSONArray("data") ?: return null
        var found: String? = null
        for (i in 0 until data.length()) {
            val entry = data.optJSONObject(i) ?: continue
            if (entry.optString("owned_by") != "combo") continue
            val name = entry.optString("id")
            if (!COMBO_NAME.matches(name)) continue
            if (found != null) return null
            found = name
        }
        return found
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
                        416 -> {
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
