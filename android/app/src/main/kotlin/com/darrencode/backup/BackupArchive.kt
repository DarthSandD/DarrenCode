package com.darrencode.backup

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The versioned backup archive: a gzipped ustar tar whose first entry is
 * `manifest.json`.
 *
 * Pure JVM on purpose. No Android types appear here, so the whole format -
 * collection, secret exclusion, checksum verification, restore planning and
 * the staged apply with rollback - is covered by plain unit tests. The
 * Android side ([BackupManager], [BackupActivity]) only moves bytes to and
 * from a folder the user picked or the Drive script.
 *
 * Collection is an allowlist, the same fail-closed shape as
 * `res/xml/data_extraction_rules.xml`: only the paths named in [ALLOWLIST]
 * are ever read, and a hard denylist is applied on top of them so a file
 * that merely sits inside an allowed directory (a token dropped into
 * `.styx/memory/`, say) still cannot leave the phone. Settings JSON is
 * scrubbed of secret-looking keys before it is written, because a settings
 * file is exactly where a pasted API key ends up.
 *
 * The tar reader and writer are hand-rolled ustar over [GZIPOutputStream] /
 * [GZIPInputStream]: the standard library has no tar, and this feature does
 * not justify a new dependency for a 512 byte header format. The reader
 * also understands GNU long names (`L`) and pax path records (`x`), so an
 * archive written by a desktop tar can be inspected here.
 *
 * With a passphrase, the whole `.tar.gz` is wrapped in the DCBKENC1
 * envelope and the file name gains a `.enc` suffix: a magic line, one
 * JSON header line, then AES-256-GCM ciphertext with the tag appended.
 * The magic and header line exactly as written are the GCM additional
 * authenticated data, so editing any header field fails authentication
 * just like editing the ciphertext. The manifest schema stays 1; the
 * envelope is an outer layer with its own version, older builds see a
 * `.enc` name they cannot read, and this build still reads plain
 * archives. The Python reference in
 * `extensions/styx-stack/scripts/darrencode_backup.py` implements the
 * identical envelope, and archives cross between the two.
 */
object BackupArchive {

    /** The manifest schema this build writes, and the newest it restores. */
    const val SCHEMA_VERSION = 1

    const val MANIFEST_NAME = "manifest.json"

    /** Archive file name prefix; the timestamp after it sorts chronologically. */
    const val ARCHIVE_PREFIX = "darrencode-backup-"
    const val ARCHIVE_SUFFIX = ".tar.gz"
    const val ENCRYPTED_SUFFIX = ".tar.gz.enc"

    // The passphrase envelope, version 1. The KDF is PBKDF2-HMAC-SHA256
    // at the OWASP recommended 600,000 iterations. Argon2id would be
    // the first choice on a desktop, but it has no platform API on
    // Android and no Python standard library implementation, while
    // PBKDF2-HMAC-SHA256 exists identically in the JCE and in hashlib.
    // That keeps the Kotlin and Python formats byte compatible, which
    // matters more here than the KDF ranking.
    const val ENVELOPE_VERSION = 1
    const val KDF_NAME = "PBKDF2-HMAC-SHA256"
    const val CIPHER_NAME = "AES-256-GCM"
    const val KDF_ITERATIONS = 600_000

    // Bounds accepted on read. The floor stops a header edited down to
    // a trivial work factor (the AAD would catch it anyway); the
    // ceiling stops a crafted header from making inspect burn minutes
    // of CPU before authentication can fail.
    private const val KDF_MIN_ITERATIONS = 100_000
    private const val KDF_MAX_ITERATIONS = 2_000_000
    private const val SALT_BYTES = 16
    private const val NONCE_BYTES = 12
    private const val KEY_BYTES = 32
    private const val TAG_BITS = 128
    private val ENVELOPE_MAGIC = "DCBKENC1\n".toByteArray(Charsets.UTF_8)

    /** One file larger than this is skipped and named in the manifest. */
    const val MAX_FILE_BYTES = 64L * 1024 * 1024

    /** The whole archive is held in memory; this bounds that. */
    const val MAX_TOTAL_BYTES = 128L * 1024 * 1024

    open class BackupException(message: String) : IOException(message)

    /**
     * The archive is encrypted and no passphrase was supplied. Distinct
     * so the UI can ask for one instead of reporting damage.
     */
    class PassphraseRequiredException : BackupException(
        "This backup is encrypted. Enter its passphrase to continue."
    )

    /**
     * Authentication failed. Wrong passphrase and damaged bytes are the
     * same event to AES-GCM, so they share one plain message.
     */
    class WrongPassphraseException : BackupException(
        "Wrong passphrase, or the backup is damaged"
    )

    /** One file inside the archive, as the manifest records it. */
    data class ManifestFile(
        val path: String,
        val sha256: String,
        val size: Long,
        val category: String,
        val mtimeMillis: Long,
    )

    /** One file collection left out, and why, as the manifest records it. */
    data class Skipped(val path: String, val reason: String)

    data class Manifest(
        val schemaVersion: Int,
        val appVersion: String,
        val createdAtMillis: Long,
        val files: List<ManifestFile>,
        val extensions: List<String>,
        val skipped: List<Skipped>,
        val scrubbedKeys: Int,
        /** True when the archive travelled inside the passphrase envelope. */
        val encrypted: Boolean = false,
    )

    /**
     * What reading an archive found. [entries] holds the verified bytes of
     * every manifest file so a restore does not read the archive twice;
     * [problems] is empty only when every checksum matched and nothing
     * unexpected was inside.
     */
    data class Inspection(
        val manifest: Manifest,
        val entries: Map<String, ByteArray>,
        val problems: List<String>,
    ) {
        val newerSchema: Boolean get() = manifest.schemaVersion > SCHEMA_VERSION
        val verified: Boolean get() = problems.isEmpty()
    }

    enum class RestoreAction { CREATE, OVERWRITE, SKIP_IDENTICAL, SKIP_NEWER_LOCAL }

    data class RestoreItem(
        val path: String,
        val category: String,
        val action: RestoreAction,
    )

    /** A dry run: what a restore would do, file by file, before it does it. */
    data class RestorePlan(
        val items: List<RestoreItem>,
        val newerSchema: Boolean,
        val problems: List<String>,
    ) {
        val creates: Int get() = items.count { it.action == RestoreAction.CREATE }
        val overwrites: Int get() = items.count { it.action == RestoreAction.OVERWRITE }
        val newerLocal: List<String> =
            items.filter { it.action == RestoreAction.SKIP_NEWER_LOCAL }.map { it.path }
        val byCategory: Map<String, Int> =
            items.filter { it.action == RestoreAction.CREATE || it.action == RestoreAction.OVERWRITE }
                .groupingBy { it.category }.eachCount()
    }

    data class RestoreResult(
        val restored: Int,
        val skippedNewerLocal: List<String>,
        val rollbackDir: File?,
    )

    // -- What may be backed up ------------------------------------------------

    private enum class Kind { FILE, DIRECTORY, SKILL_FILES }

    private data class Allowed(val relativePath: String, val category: String, val kind: Kind)

    /**
     * The allowlist, relative to the home directory. Anything not named
     * here is never read, however harmless it looks.
     */
    private val ALLOWLIST = listOf(
        Allowed(".darrencode/data/Machine/settings.json", "editor", Kind.FILE),
        Allowed(".darrencode/User/settings.json", "editor", Kind.FILE),
        Allowed(".darrencode/User/keybindings.json", "editor", Kind.FILE),
        Allowed(".darrencode/User/snippets", "editor", Kind.DIRECTORY),
        Allowed(".styx/memory", "styx", Kind.DIRECTORY),
        Allowed(".styx/memory_inbox.jsonl", "styx", Kind.FILE),
        Allowed(".claude/CLAUDE.md", "claude", Kind.FILE),
        Allowed(".claude/settings.json", "claude", Kind.FILE),
        Allowed(".claude/skills", "claude", Kind.SKILL_FILES),
        Allowed(".hermes/config.yaml", "hermes", Kind.FILE),
    )

    /** Where installed extension names are read from; names only, never contents. */
    private const val EXTENSIONS_DIR = ".darrencode/extensions"

    /**
     * The hard denylist, applied to every candidate the allowlist produced.
     * Segment based and case insensitive: a file called `MyToken.json`
     * inside an allowed directory is still a token.
     */
    internal fun isDenied(relativePath: String): Boolean {
        val path = relativePath.replace('\\', '/').lowercase(Locale.ROOT)
        if (path == ".darrencode/data/token") return true
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".ssh" }) return true
        val name = segments.lastOrNull() ?: return true
        if (name.startsWith(".env")) return true
        if (name.startsWith("id_rsa")) return true
        if (name.endsWith(".pem") || name.endsWith(".key")) return true
        if ("credential" in name || "token" in name || "secret" in name) return true
        return false
    }

    /** A path that may be written back under home, or null when it may not. */
    internal fun safeRelativePath(name: String): String? {
        val path = name.replace('\\', '/').trim()
        if (path.isEmpty() || path.startsWith("/")) return null
        val segments = path.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        // A drive-letter or scheme spelling has no business in a tar entry.
        if (segments.first().contains(':')) return null
        return path
    }

    // -- Create ---------------------------------------------------------------

    private data class Collected(
        val bytes: Map<String, ByteArray>,
        val categories: Map<String, String>,
        val mtimes: Map<String, Long>,
        val extensions: List<String>,
        val skipped: List<Skipped>,
        val scrubbedKeys: Int,
    )

    /**
     * Writes a backup of [home] to [out] and returns its manifest.
     * [createdAtMillis] is a parameter rather than a clock read so tests
     * (and the archive file name) can pin it.
     */
    fun create(
        home: File,
        appVersion: String,
        createdAtMillis: Long,
        out: OutputStream,
        passphrase: CharArray? = null,
    ): Manifest {
        val collected = collect(home)
        val files = collected.bytes.keys.sorted().map { path ->
            val bytes = collected.bytes.getValue(path)
            ManifestFile(
                path = path,
                sha256 = sha256Hex(bytes),
                size = bytes.size.toLong(),
                category = collected.categories[path] ?: "editor",
                mtimeMillis = collected.mtimes[path] ?: createdAtMillis,
            )
        }
        val manifest = Manifest(
            schemaVersion = SCHEMA_VERSION,
            appVersion = appVersion,
            createdAtMillis = createdAtMillis,
            files = files,
            extensions = collected.extensions,
            skipped = collected.skipped,
            scrubbedKeys = collected.scrubbedKeys,
            encrypted = passphrase != null,
        )
        // Encryption wraps the finished .tar.gz whole, so that path
        // buffers it; the plain path still streams to the caller.
        val sink: OutputStream = if (passphrase != null) ByteArrayOutputStream() else out
        GZIPOutputStream(sink).use { gzip ->
            writeTarEntry(gzip, MANIFEST_NAME, manifestToJson(manifest).toByteArray(Charsets.UTF_8), createdAtMillis)
            for (file in files) {
                writeTarEntry(gzip, file.path, collected.bytes.getValue(file.path), file.mtimeMillis)
            }
            // Two zero blocks end a tar.
            gzip.write(ByteArray(1024))
        }
        if (passphrase != null) {
            out.write(encryptEnvelope((sink as ByteArrayOutputStream).toByteArray(), passphrase))
        }
        return manifest
    }

    /**
     * [create] into memory, for callers that then hand bytes to SAF or
     * Drive. A non-null [passphrase] wraps the archive in the
     * passphrase envelope; the caller names the file with
     * [ENCRYPTED_SUFFIX]. The passphrase is used and dropped, never
     * logged or stored, and the caller's array is left untouched.
     */
    fun createBytes(
        home: File,
        appVersion: String,
        createdAtMillis: Long,
        passphrase: CharArray? = null,
    ): Pair<Manifest, ByteArray> {
        if (passphrase != null && passphrase.isEmpty()) {
            throw BackupException("Enter a passphrase, or turn encryption off")
        }
        val buffer = ByteArrayOutputStream()
        val manifest = create(home, appVersion, createdAtMillis, buffer, passphrase)
        return manifest to buffer.toByteArray()
    }

    private fun collect(home: File): Collected {
        val bytes = LinkedHashMap<String, ByteArray>()
        val categories = HashMap<String, String>()
        val mtimes = HashMap<String, Long>()
        val skipped = mutableListOf<Skipped>()
        var scrubbed = 0
        var total = 0L

        fun add(relativePath: String, category: String, file: File) {
            if (isDenied(relativePath)) {
                skipped += Skipped(relativePath, "secret-looking name, never backed up")
                return
            }
            if (Files.isSymbolicLink(file.toPath())) {
                skipped += Skipped(relativePath, "symbolic link, not followed")
                return
            }
            if (!file.isFile) return
            if (file.length() > MAX_FILE_BYTES) {
                skipped += Skipped(relativePath, "larger than ${MAX_FILE_BYTES / (1024 * 1024)} MB")
                return
            }
            var content = try {
                file.readBytes()
            } catch (e: IOException) {
                skipped += Skipped(relativePath, "could not be read")
                return
            }
            if (relativePath.endsWith(".json", ignoreCase = true)) {
                val result = scrubSettingsJson(content)
                content = result.first
                scrubbed += result.second
            }
            if (relativePath == ".hermes/config.yaml") {
                // A YAML config holds API keys the same way settings JSON
                // does; blank secret-looking values line by line.
                val secretLine = Regex(
                    """^(\s*[\w.-]*(?:token|secret|password|passwd|api[_-]?key)[\w.-]*\s*:).*$""",
                    RegexOption.IGNORE_CASE,
                )
                val cleaned = content.toString(Charsets.UTF_8).lines().map { line ->
                    val match = secretLine.find(line)
                    if (match != null) {
                        scrubbed++
                        match.groupValues[1] + " \"\""
                    } else {
                        line
                    }
                }
                content = cleaned.joinToString("\n").toByteArray(Charsets.UTF_8)
            }
            total += content.size
            if (total > MAX_TOTAL_BYTES) {
                throw BackupException("Backup would be larger than ${MAX_TOTAL_BYTES / (1024 * 1024)} MB")
            }
            bytes[relativePath] = content
            categories[relativePath] = category
            mtimes[relativePath] = file.lastModified()
        }

        fun addDirectory(relativePath: String, category: String, dir: File, skillFilesOnly: Boolean) {
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                val childRel = "$relativePath/${child.name}"
                when {
                    Files.isSymbolicLink(child.toPath()) ->
                        skipped += Skipped(childRel, "symbolic link, not followed")
                    child.isDirectory -> addDirectory(childRel, category, child, skillFilesOnly)
                    child.isFile && (!skillFilesOnly || child.name == "SKILL.md") ->
                        add(childRel, category, child)
                }
            }
        }

        for (allowed in ALLOWLIST) {
            val target = File(home, allowed.relativePath)
            when (allowed.kind) {
                Kind.FILE -> if (target.isFile) add(allowed.relativePath, allowed.category, target)
                Kind.DIRECTORY ->
                    if (target.isDirectory) addDirectory(allowed.relativePath, allowed.category, target, false)
                Kind.SKILL_FILES ->
                    if (target.isDirectory) addDirectory(allowed.relativePath, allowed.category, target, true)
            }
        }

        // Extension names only: reinstalling them is the store's job, but the
        // list is what tells a restore on a new phone what was there.
        val extensionsDir = File(home, EXTENSIONS_DIR)
        val extensions = (extensionsDir.listFiles() ?: emptyArray())
            .filter { it.isDirectory }
            .map { it.name }
            .sorted()

        return Collected(bytes, categories, mtimes, extensions, skipped, scrubbed)
    }

    // -- Settings scrub ---------------------------------------------------------

    private val SECRET_KEY = Regex("(?i)token|secret|password|api[_-]?key|passwd|private[_-]?key")

    /**
     * Removes secret-looking keys from a settings JSON document, at any
     * depth. Returns the (possibly unchanged) bytes and how many keys went.
     *
     * VS Code settings are JSONC in the wild - comments and trailing commas
     * are normal - so a strict parse failing is not an error. The fallback
     * blanks string values of secret-looking keys in the raw text, which
     * keeps the comments and the rest of the file exactly as written.
     */
    internal fun scrubSettingsJson(content: ByteArray): Pair<ByteArray, Int> {
        val text = content.toString(Charsets.UTF_8)
        val parsed = try {
            JSONObject(text)
        } catch (e: Exception) {
            null
        }
        if (parsed != null) {
            val removed = scrubJsonObject(parsed)
            if (removed == 0) return content to 0
            return parsed.toString(2).toByteArray(Charsets.UTF_8) to removed
        }
        var removed = 0
        val pattern = Regex(""""([^"]*(?:token|secret|password|api[_-]?key|passwd)[^"]*)"\s*:\s*"(?:[^"\\]|\\.)*"""", RegexOption.IGNORE_CASE)
        val scrubbedText = pattern.replace(text) { match ->
            removed++
            "\"${match.groupValues[1]}\": \"\""
        }
        return scrubbedText.toByteArray(Charsets.UTF_8) to removed
    }

    private fun scrubJsonObject(obj: JSONObject): Int {
        var removed = 0
        val keys = obj.keys().asSequence().toList()
        for (key in keys) {
            if (SECRET_KEY.containsMatchIn(key)) {
                obj.remove(key)
                removed++
            } else {
                removed += scrubJsonValue(obj.opt(key))
            }
        }
        return removed
    }

    private fun scrubJsonValue(value: Any?): Int = when (value) {
        is JSONObject -> scrubJsonObject(value)
        is JSONArray -> (0 until value.length()).sumOf { scrubJsonValue(value.opt(it)) }
        else -> 0
    }

    // -- Inspect ----------------------------------------------------------------

    /**
     * Reads an archive fully, verifies every manifest checksum, and reports
     * anything unexpected instead of throwing on it, so the UI can show the
     * problem in plain words. A file that is not a gzipped tar with a
     * manifest at all throws [BackupException].
     */
    fun inspect(input: InputStream, passphrase: CharArray? = null): Inspection {
        val bytes = input.readBytes()
        val plain = when {
            isEncrypted(bytes) -> decryptEnvelope(bytes, passphrase)
            else -> bytes
        }
        val raw = readTar(ByteArrayInputStream(plain))
        val manifestBytes = raw[MANIFEST_NAME]
            ?: throw BackupException("This file has no backup manifest in it")
        val manifest = manifestFromJson(manifestBytes.toString(Charsets.UTF_8))
        val problems = mutableListOf<String>()
        val entries = LinkedHashMap<String, ByteArray>()
        for (file in manifest.files) {
            val safe = safeRelativePath(file.path)
            if (safe == null) {
                problems += "${file.path} (unsafe path, refused)"
                continue
            }
            if (isDenied(safe)) {
                problems += "$safe (secret-looking name, refused)"
                continue
            }
            if (!isAllowlistedPath(safe)) {
                problems += "$safe (not a path a backup may contain, refused)"
                continue
            }
            val content = raw[safe]
            if (content == null) {
                problems += "$safe (listed in the manifest but missing from the archive)"
                continue
            }
            if (content.size.toLong() != file.size) {
                problems += "$safe (size does not match the manifest)"
                continue
            }
            if (sha256Hex(content) != file.sha256) {
                problems += "$safe (checksum does not match, the backup is damaged)"
                continue
            }
            entries[safe] = content
        }
        for (name in raw.keys) {
            if (name != MANIFEST_NAME && manifest.files.none { it.path == name }) {
                problems += "$name (in the archive but not in the manifest, ignored)"
            }
        }
        return Inspection(manifest, entries, problems)
    }

    /**
     * [inspect] over bytes already in memory. An encrypted archive
     * without a passphrase throws [PassphraseRequiredException]; a
     * wrong passphrase or damaged envelope throws
     * [WrongPassphraseException]. A plain archive ignores [passphrase].
     */
    fun inspectBytes(bytes: ByteArray, passphrase: CharArray? = null): Inspection =
        inspect(ByteArrayInputStream(bytes), passphrase)

    /** True when [bytes] carry the passphrase envelope magic. */
    fun isEncrypted(bytes: ByteArray): Boolean =
        bytes.size >= ENVELOPE_MAGIC.size &&
            ENVELOPE_MAGIC.indices.all { bytes[it] == ENVELOPE_MAGIC[it] }

    // -- Restore ------------------------------------------------------------------

    /**
     * The dry run. A local file counts as newer when it was modified after
     * the backup was made and its contents differ; identical contents are
     * never "newer", however fresh the timestamp.
     */
    fun planRestore(home: File, inspection: Inspection): RestorePlan {
        val items = inspection.manifest.files.mapNotNull { file ->
            val safe = safeRelativePath(file.path) ?: return@mapNotNull null
            val content = inspection.entries[safe] ?: return@mapNotNull null
            val local = File(home, safe)
            val action = when {
                !local.isFile -> RestoreAction.CREATE
                local.readBytes().contentEquals(content) -> RestoreAction.SKIP_IDENTICAL
                local.lastModified() > inspection.manifest.createdAtMillis ->
                    RestoreAction.SKIP_NEWER_LOCAL
                else -> RestoreAction.OVERWRITE
            }
            RestoreItem(safe, file.category, action)
        }
        return RestorePlan(items, inspection.newerSchema, inspection.problems)
    }

    /**
     * Applies a restore. Refuses a newer schema, a damaged archive, and -
     * unless [force] - overwriting local files newer than the backup.
     *
     * The apply is staged: incoming files land under
     * `.darrencode/backup-rollback/<timestamp>/staged`, the files they
     * replace are copied to `previous` beside them, and only then is each
     * staged file moved into place. A failure part-way rolls every applied
     * file back from `previous` (and removes files the restore created), so
     * home is never left half restored. The rollback directory stays after
     * success too: it is the undo copy, and deleting it is the user's call.
     */
    fun restore(home: File, inspection: Inspection, force: Boolean, nowMillis: Long): RestoreResult {
        if (inspection.newerSchema) {
            throw BackupException(
                "This backup was made by a newer version of DarrenCode. Update the app, then restore."
            )
        }
        if (!inspection.verified) {
            throw BackupException("This backup did not pass its checks: ${inspection.problems.first()}")
        }
        val plan = planRestore(home, inspection)
        if (plan.newerLocal.isNotEmpty() && !force) {
            throw BackupException(
                "Some files on this phone are newer than the backup: ${plan.newerLocal.first()}"
            )
        }
        val toApply = plan.items.filter {
            it.action == RestoreAction.CREATE ||
                it.action == RestoreAction.OVERWRITE ||
                (force && it.action == RestoreAction.SKIP_NEWER_LOCAL)
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(nowMillis))
        val rollbackDir = File(home, ".darrencode/backup-rollback/$stamp")
        val stagedDir = File(rollbackDir, "staged")
        val previousDir = File(rollbackDir, "previous")
        stagedDir.mkdirs()
        previousDir.mkdirs()

        // Stage everything and snapshot what will be replaced, before any
        // live file is touched.
        for (item in toApply) {
            val staged = File(stagedDir, item.path)
            staged.parentFile?.mkdirs()
            staged.writeBytes(inspection.entries.getValue(item.path))
            val local = File(home, item.path)
            if (local.isFile) {
                val previous = File(previousDir, item.path)
                previous.parentFile?.mkdirs()
                local.copyTo(previous, overwrite = true)
            }
        }

        val applied = mutableListOf<RestoreItem>()
        try {
            for (item in toApply) {
                val local = File(home, item.path)
                local.parentFile?.mkdirs()
                // Write beside the target, then rename over it: a crash
                // mid-copy leaves the old file, not a truncated one.
                val temp = File(local.parentFile, ".${local.name}.restore-tmp")
                File(stagedDir, item.path).copyTo(temp, overwrite = true)
                if (!temp.renameTo(local)) {
                    temp.copyTo(local, overwrite = true)
                    temp.delete()
                }
                val mtime = inspection.manifest.files.first { it.path == item.path }.mtimeMillis
                if (mtime > 0) local.setLastModified(mtime)
                applied += item
            }
        } catch (e: IOException) {
            // Roll back what landed, newest first.
            for (item in applied.asReversed()) {
                val local = File(home, item.path)
                val previous = File(previousDir, item.path)
                try {
                    if (previous.isFile) {
                        previous.copyTo(local, overwrite = true)
                    } else {
                        local.delete()
                    }
                } catch (rollbackFailure: IOException) {
                    // Nothing better exists; the previous copies stay in the
                    // rollback directory for a manual undo.
                }
            }
            throw BackupException("Restore failed part-way and was rolled back: ${e.message}")
        }
        // Restored editor files are not live until the workbench's IndexedDB
        // holds them: the User tab reads that store, not these files. The
        // marker is what the settings mirror page script checks on load to
        // seed IndexedDB from the files and reload once, instead of
        // mirroring the pre-restore WebView state back over them. The path
        // is UserSettingsMirror.RESTORE_PENDING under its USER_DIR, spelled
        // out because this object stays pure JVM and that one does not.
        if (applied.any { it.path.startsWith(".darrencode/User/") }) {
            try {
                File(home, ".darrencode/User/.restore-pending").writeText("1")
            } catch (e: IOException) {
                // The files landed; without the marker they seed only when
                // IndexedDB is empty. Failing the restore over the marker
                // would roll back a good apply for a missing hint.
            }
        }
        return RestoreResult(
            restored = applied.size,
            skippedNewerLocal = if (force) emptyList() else plan.newerLocal,
            rollbackDir = rollbackDir,
        )
    }

    // -- Naming and pruning -------------------------------------------------------

    /**
     * `darrencode-backup-20261213-093015.tar.gz`, local time, sortable.
     * Encrypted archives append `.enc`; the timestamp still leads, so
     * plain and encrypted names sort together chronologically.
     */
    fun archiveName(createdAtMillis: Long, encrypted: Boolean = false): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(createdAtMillis))
        return "$ARCHIVE_PREFIX$stamp${if (encrypted) ENCRYPTED_SUFFIX else ARCHIVE_SUFFIX}"
    }

    fun isArchiveName(name: String): Boolean =
        name.startsWith(ARCHIVE_PREFIX) &&
            (name.endsWith(ENCRYPTED_SUFFIX) || name.endsWith(ARCHIVE_SUFFIX))

    /**
     * Which of [names] to delete so the newest [keep] backups remain.
     * Names sort chronologically by construction, so no timestamps need
     * reading back. Non-backup names are never returned.
     */
    fun backupsToPrune(names: List<String>, keep: Int): List<String> {
        val backups = names.filter { isArchiveName(it) }.sortedDescending()
        return backups.drop(keep.coerceAtLeast(1))
    }

    /**
     * Whether [path] is a path collection could have produced. Restore
     * refuses anything else, so a crafted archive cannot write outside the
     * allowlist even with a valid manifest. The backup-settings file the
     * Python reference collects is allowed here for interop, though this
     * side does not collect it.
     */
    internal fun isAllowlistedPath(path: String): Boolean {
        if (ALLOWLIST.any { it.kind == Kind.FILE && it.relativePath == path }) return true
        if (path == ".config/darrencode/backup-settings.json") return true
        if (path.startsWith(".darrencode/User/snippets/")) return true
        if (path.startsWith(".styx/memory/")) return true
        if (path.startsWith(".claude/skills/") && path.endsWith("/SKILL.md")) return true
        return false
    }

    private fun isoUtc(millis: Long): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        format.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return format.format(Date(millis))
    }

    private fun parseCreatedAt(value: Any?): Long = when (value) {
        is Number -> value.toLong()
        is String -> {
            // The reference writes microseconds; SSS would read six digits
            // as a millisecond count, so trim the fraction to three first.
            val trimmed = value.replace(Regex("""\.(\d{3})\d+Z$"""), ".$1Z")
            val patterns = listOf("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss'Z'")
            var parsed = 0L
            for (pattern in patterns) {
                try {
                    val format = SimpleDateFormat(pattern, Locale.US)
                    format.timeZone = java.util.TimeZone.getTimeZone("UTC")
                    parsed = format.parse(trimmed)?.time ?: 0L
                    break
                } catch (e: Exception) {
                    // Try the next spelling.
                }
            }
            parsed
        }
        else -> 0L
    }

    // -- Manifest JSON --------------------------------------------------------------

    internal fun manifestToJson(manifest: Manifest): String {
        val root = JSONObject()
        root.put("schemaVersion", manifest.schemaVersion)
        root.put("appVersion", manifest.appVersion)
        // ISO UTC, the reference format in
        // extensions/styx-stack/scripts/darrencode_backup.py, so an archive
        // from either side inspects on the other.
        root.put("createdAt", isoUtc(manifest.createdAtMillis))
        root.put("scrubbedSecretKeys", manifest.scrubbedKeys)
        val files = JSONArray()
        for (file in manifest.files) {
            val entry = JSONObject()
            entry.put("path", file.path)
            entry.put("sha256", file.sha256)
            entry.put("size", file.size)
            entry.put("category", file.category)
            entry.put("mtime", file.mtimeMillis)
            files.put(entry)
        }
        root.put("files", files)
        root.put("extensions", JSONArray(manifest.extensions))
        val skipped = JSONArray()
        for (entry in manifest.skipped) {
            val item = JSONObject()
            item.put("path", entry.path)
            item.put("reason", entry.reason)
            skipped.put(item)
        }
        root.put("skipped", skipped)
        // Inside the envelope when encrypted, so it is only readable
        // with the passphrase, like everything else.
        val encryption = JSONObject()
        encryption.put("enabled", manifest.encrypted)
        if (manifest.encrypted) {
            encryption.put("cipher", CIPHER_NAME)
            encryption.put("kdf", KDF_NAME)
        }
        root.put("encryption", encryption)
        return root.toString(2)
    }

    internal fun manifestFromJson(text: String): Manifest {
        val root = try {
            JSONObject(text)
        } catch (e: Exception) {
            throw BackupException("The backup manifest could not be read")
        }
        val filesJson = root.optJSONArray("files") ?: JSONArray()
        val files = (0 until filesJson.length()).map { index ->
            val entry = filesJson.getJSONObject(index)
            ManifestFile(
                path = entry.optString("path"),
                sha256 = entry.optString("sha256"),
                size = entry.optLong("size", -1),
                category = entry.optString("category", "editor"),
                mtimeMillis = entry.optLong("mtime", 0),
            )
        }
        fun stringList(key: String): List<String> {
            val array = root.optJSONArray(key) ?: return emptyList()
            return (0 until array.length()).map { array.optString(it) }
        }
        val skippedJson = root.optJSONArray("skipped") ?: JSONArray()
        val skipped = (0 until skippedJson.length()).map { index ->
            val item = skippedJson.optJSONObject(index)
            if (item != null) {
                Skipped(item.optString("path"), item.optString("reason"))
            } else {
                Skipped(skippedJson.optString(index), "")
            }
        }
        return Manifest(
            schemaVersion = root.optInt("schemaVersion", -1),
            appVersion = root.optString("appVersion", ""),
            createdAtMillis = parseCreatedAt(root.opt("createdAt")),
            files = files,
            extensions = stringList("extensions"),
            skipped = skipped,
            scrubbedKeys = root.optInt("scrubbedSecretKeys", root.optInt("scrubbedKeys", 0)),
            encrypted = root.optJSONObject("encryption")?.optBoolean("enabled", false) ?: false,
        )
    }

    // -- Passphrase envelope ----------------------------------------------------

    private fun encryptEnvelope(plain: ByteArray, passphrase: CharArray): ByteArray {
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val nonce = ByteArray(NONCE_BYTES).also { random.nextBytes(it) }
        // Built by hand so the header bytes are exact and identical in
        // shape to the Python reference; they are authenticated as AAD.
        val header = "{\"version\":$ENVELOPE_VERSION,\"kdf\":\"$KDF_NAME\"," +
            "\"iterations\":$KDF_ITERATIONS," +
            "\"salt\":\"${Base64.getEncoder().encodeToString(salt)}\"," +
            "\"nonce\":\"${Base64.getEncoder().encodeToString(nonce)}\"," +
            "\"cipher\":\"$CIPHER_NAME\"}"
        val aad = ENVELOPE_MAGIC + header.toByteArray(Charsets.UTF_8) + '\n'.code.toByte()
        val key = deriveKey(passphrase, salt, KDF_ITERATIONS)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(TAG_BITS, nonce),
            )
            cipher.updateAAD(aad)
            // JCE appends the GCM tag to the ciphertext, as the format says.
            return aad + cipher.doFinal(plain)
        } finally {
            key.fill(0)
        }
    }

    private fun decryptEnvelope(bytes: ByteArray, passphrase: CharArray?): ByteArray {
        if (passphrase == null || passphrase.isEmpty()) {
            throw PassphraseRequiredException()
        }
        var headerEnd = -1
        for (i in ENVELOPE_MAGIC.size until bytes.size) {
            if (bytes[i] == '\n'.code.toByte()) {
                headerEnd = i
                break
            }
        }
        if (headerEnd < 0) throw WrongPassphraseException()
        val aad = bytes.copyOfRange(0, headerEnd + 1)
        val header = try {
            JSONObject(
                bytes.copyOfRange(ENVELOPE_MAGIC.size, headerEnd).toString(Charsets.UTF_8)
            )
        } catch (e: Exception) {
            throw WrongPassphraseException()
        }
        val salt: ByteArray
        val nonce: ByteArray
        val iterations: Int
        try {
            salt = Base64.getDecoder().decode(header.getString("salt"))
            nonce = Base64.getDecoder().decode(header.getString("nonce"))
            iterations = header.getInt("iterations")
        } catch (e: Exception) {
            throw WrongPassphraseException()
        }
        val valid = header.optInt("version", -1) == ENVELOPE_VERSION &&
            header.optString("kdf") == KDF_NAME &&
            header.optString("cipher") == CIPHER_NAME &&
            iterations in KDF_MIN_ITERATIONS..KDF_MAX_ITERATIONS &&
            salt.size == SALT_BYTES &&
            nonce.size == NONCE_BYTES
        if (!valid) throw WrongPassphraseException()
        val key = deriveKey(passphrase, salt, iterations)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(TAG_BITS, nonce),
            )
            cipher.updateAAD(aad)
            return cipher.doFinal(bytes, headerEnd + 1, bytes.size - headerEnd - 1)
        } catch (e: Exception) {
            // AEADBadTagException for a wrong passphrase or any tamper,
            // header included, because the header is the AAD.
            throw WrongPassphraseException()
        } finally {
            key.fill(0)
        }
    }

    /**
     * PBKDF2-HMAC-SHA256 over the UTF-8 passphrase, one 32 byte block.
     *
     * Written out over [Mac] instead of SecretKeyFactory with
     * PBEKeySpec on purpose: how PBEKeySpec turns chars into bytes is
     * provider defined, and the envelope must derive the identical key
     * on Android, on the JVM, and in Python hashlib. UTF-8 here is the
     * contract. The caller wipes the returned key bytes after use.
     */
    internal fun deriveKey(passphrase: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val passwordBytes = utf8Bytes(passphrase)
        try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(passwordBytes, "HmacSHA256"))
            // U1 = PRF(password, salt || INT32_BE(1)); the key is one
            // block because 32 bytes is the SHA-256 output size.
            mac.update(salt)
            var u = mac.doFinal(byteArrayOf(0, 0, 0, 1))
            val key = u.copyOf()
            repeat(iterations - 1) {
                u = mac.doFinal(u)
                for (i in key.indices) key[i] = (key[i].toInt() xor u[i].toInt()).toByte()
            }
            u.fill(0)
            return key
        } finally {
            passwordBytes.fill(0)
        }
    }

    /** UTF-8 encoding of [chars] without an intermediate String. */
    private fun utf8Bytes(chars: CharArray): ByteArray {
        val buffer: ByteBuffer = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(chars))
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        if (buffer.hasArray()) buffer.array().fill(0)
        return bytes
    }

    // -- ustar tar --------------------------------------------------------------------

    private fun writeTarEntry(out: OutputStream, name: String, content: ByteArray, mtimeMillis: Long) {
        val header = ByteArray(512)
        // ustar splits a long name into prefix (155) + name (100) at a slash.
        var nameField = name
        var prefixField = ""
        if (name.toByteArray(Charsets.UTF_8).size > 100) {
            val split = name.lastIndexOf('/', name.length - 2)
            require(split > 0) { "Path too long for a tar header: $name" }
            prefixField = name.substring(0, split)
            nameField = name.substring(split + 1)
            require(nameField.toByteArray(Charsets.UTF_8).size <= 100) { "Path too long: $name" }
            require(prefixField.toByteArray(Charsets.UTF_8).size <= 155) { "Path too long: $name" }
        }
        fun put(offset: Int, length: Int, value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            System.arraycopy(bytes, 0, header, offset, minOf(bytes.size, length))
        }
        fun putOctal(offset: Int, length: Int, value: Long) {
            val text = value.toString(8).padStart(length - 1, '0')
            put(offset, length - 1, text)
            header[offset + length - 1] = 0
        }
        put(0, 100, nameField)
        putOctal(100, 8, 0b110100100) // 0644
        putOctal(108, 8, 0)
        putOctal(116, 8, 0)
        putOctal(124, 12, content.size.toLong())
        putOctal(136, 12, mtimeMillis / 1000)
        header[156] = '0'.code.toByte()
        put(257, 6, "ustar")
        put(263, 2, "00")
        if (prefixField.isNotEmpty()) put(345, 155, prefixField)
        // Checksum: the field itself counts as spaces while summing.
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        val checksum = header.sumOf { it.toInt() and 0xFF }
        put(148, 6, checksum.toString(8).padStart(6, '0'))
        header[154] = 0
        header[155] = ' '.code.toByte()
        out.write(header)
        out.write(content)
        val padding = (512 - content.size % 512) % 512
        if (padding > 0) out.write(ByteArray(padding))
    }

    private fun readTar(input: InputStream): Map<String, ByteArray> {
        val entries = LinkedHashMap<String, ByteArray>()
        val gzip = try {
            GZIPInputStream(input)
        } catch (e: IOException) {
            throw BackupException("This file is not a DarrenCode backup")
        }
        gzip.use { stream ->
            var pendingName: String? = null
            while (true) {
                val header = ByteArray(512)
                val read = readFully(stream, header)
                if (read == 0) break
                if (read < 512) throw BackupException("This backup is truncated")
                if (header.all { it == 0.toByte() }) break
                val size = parseOctal(header, 124, 12)
                val type = header[156].toInt().toChar()
                val content = ByteArray(size.toInt())
                if (readFully(stream, content) < content.size) {
                    throw BackupException("This backup is truncated")
                }
                val padding = (512 - size % 512) % 512
                if (padding > 0) readFully(stream, ByteArray(padding.toInt()))
                when (type) {
                    'L' -> pendingName = content.toString(Charsets.UTF_8).trimEnd('\u0000')
                    'x', 'g' -> {
                        // pax extended header: only the path record matters.
                        val text = content.toString(Charsets.UTF_8)
                        val pathRecord = Regex("""\d+ path=([^\n]*)\n""").find(text)
                        if (pathRecord != null) pendingName = pathRecord.groupValues[1]
                    }
                    '0', '\u0000' -> {
                        val prefix = headerString(header, 345, 155)
                        val name = headerString(header, 0, 100)
                        val full = pendingName
                            ?: if (prefix.isNotEmpty()) "$prefix/$name" else name
                        pendingName = null
                        if (entries.put(full, content) != null) {
                            throw BackupException("This backup lists $full twice")
                        }
                    }
                    '5' -> pendingName = null // directory entry, nothing to store
                    else -> pendingName = null // links and devices are never restored
                }
            }
        }
        return entries
    }

    private fun readFully(stream: InputStream, buffer: ByteArray): Int {
        var offset = 0
        while (offset < buffer.size) {
            val read = stream.read(buffer, offset, buffer.size - offset)
            if (read < 0) break
            offset += read
        }
        return offset
    }

    private fun headerString(header: ByteArray, offset: Int, length: Int): String {
        val slice = header.copyOfRange(offset, offset + length)
        val end = slice.indexOf(0).let { if (it < 0) slice.size else it }
        return slice.copyOf(end).toString(Charsets.UTF_8)
    }

    private fun parseOctal(header: ByteArray, offset: Int, length: Int): Long {
        val text = headerString(header, offset, length).trim()
        if (text.isEmpty()) return 0
        return text.toLongOrNull(8)
            ?: throw BackupException("This backup has a damaged header")
    }

    internal fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
