package com.darrencode.setup

import com.darrencode.util.Logger
import org.json.JSONObject
import java.io.File

/**
 * User settings, keybindings and snippets as real files.
 *
 * The workbench is a web client, so its User tab writes to
 * `vscode-userdata:/User/settings.json`, which upstream backs with IndexedDB
 * (`vscode-web-db`, store `vscode-userdata-store`, key = URI path, value =
 * bytes or string; `registerIndexedDBFileSystemProviders` in
 * `workbench/browser/web.main.ts` at the pinned VSCODE_COMMIT). Nothing
 * outside the WebView can see that store: the terminal cannot edit the file,
 * backup cannot archive it (the backup allowlist already names
 * `.darrencode/User/settings.json` and friends, files that never existed),
 * and a future sync or profile export has nothing to read.
 *
 * This mirror is the smallest correct step: the page reads its own
 * IndexedDB entries and hands them over the bridge, and they land as plain
 * files under `~/.darrencode/User/`, the layout desktop VS Code uses and
 * the backup allowlist already expects. The other direction runs only when
 * there is nothing to lose: the IndexedDB entry is missing (fresh install,
 * cleared WebView storage) or a restore just landed files and left the
 * pending marker. Then the files seed IndexedDB and the page reloads once.
 * While IndexedDB holds settings, it stays the source of truth and the
 * files are its mirror, so an external edit to a file is overwritten by the
 * next mirror pass rather than fought over. Sync and profiles build on the
 * files later; neither is built here.
 */
object UserSettingsMirror {

    private const val TAG = "UserSettingsMirror"

    /** Where the mirrored files live, relative to the Linux home. */
    const val USER_DIR = ".darrencode/User"

    /**
     * Left by a restore that landed editor files, so the next page load
     * seeds IndexedDB from them instead of mirroring the old WebView state
     * back over the restore. Cleared by the page once seeded.
     */
    const val RESTORE_PENDING = ".restore-pending"

    /** One settings document is text a person wrote; anything past this is not. */
    private const val MAX_FILE_BYTES = 1024 * 1024
    private const val MAX_SNAPSHOT_BYTES = 4 * 1024 * 1024

    private val SNIPPET_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]*\\.json")

    /**
     * The IndexedDB keys this mirror carries, as paths relative to [USER_DIR].
     * Default profile only: named profiles live under `/User/profiles/<id>/`
     * in the same store and are a later lane, named in the parity audit.
     */
    fun relativePathFor(indexedDbKey: String): String? = when {
        indexedDbKey == "/User/settings.json" -> "settings.json"
        indexedDbKey == "/User/keybindings.json" -> "keybindings.json"
        indexedDbKey.startsWith("/User/snippets/") -> {
            val name = indexedDbKey.removePrefix("/User/snippets/")
            if (SNIPPET_NAME.matches(name)) "snippets/$name" else null
        }
        else -> null
    }

    fun indexedDbKeyFor(relativePath: String): String? = when {
        relativePath == "settings.json" -> "/User/settings.json"
        relativePath == "keybindings.json" -> "/User/keybindings.json"
        relativePath.startsWith("snippets/") -> {
            val name = relativePath.removePrefix("snippets/")
            if (SNIPPET_NAME.matches(name)) "/User/snippets/$name" else null
        }
        else -> null
    }

    private fun userDir(home: File) = File(home, USER_DIR)

    /**
     * Writes one complete IndexedDB snapshot to the files, atomically per
     * file. Returns false, changing nothing it can avoid changing, when the
     * snapshot is not the shape the page sends.
     *
     * An empty snapshot never deletes: it is what a page whose IndexedDB
     * read raced the workbench's own first write would send, and treating
     * it as "the user deleted everything" would wipe the restored files
     * the seed-in direction exists to apply. Snippet files absent from a
     * non-empty snapshot are pruned, because a deleted snippet should not
     * come back from the mirror on the next restore.
     */
    fun writeSnapshot(home: File, snapshotJson: String): Boolean {
        if (snapshotJson.length > MAX_SNAPSHOT_BYTES) return false
        val snapshot = try {
            JSONObject(snapshotJson)
        } catch (e: Exception) {
            Logger.w(TAG, "Refusing a user settings snapshot that is not JSON")
            return false
        }
        val files = LinkedHashMap<String, String>()
        for (key in snapshot.keys()) {
            val relative = relativePathFor(key) ?: continue
            val content = snapshot.optString(key, null) ?: return false
            if (content.toByteArray(Charsets.UTF_8).size > MAX_FILE_BYTES) return false
            files[relative] = content
        }
        if (files.isEmpty()) return true
        val dir = userDir(home)
        for ((relative, content) in files) {
            val target = File(dir, relative)
            target.parentFile?.mkdirs()
            val existing = if (target.isFile) target.readText() else null
            if (existing == content) continue
            if (!writeAtomically(target, throughLink = true) { it.write(content.toByteArray()) }) {
                Logger.w(TAG, "Could not mirror $relative to a file")
                return false
            }
        }
        val snippetsDir = File(dir, "snippets")
        snippetsDir.listFiles()?.forEach { file ->
            if (file.isFile && SNIPPET_NAME.matches(file.name) &&
                "snippets/${file.name}" !in files
            ) {
                file.delete()
            }
        }
        return true
    }

    /**
     * The files as the page needs them for seed-in: a JSON object of
     * IndexedDB key to content, plus whether a restore is waiting to be
     * applied. Oversized or unreadable files are left out rather than
     * failing the whole read.
     */
    fun readFilesJson(home: File): String {
        val dir = userDir(home)
        val files = JSONObject()
        fun add(relative: String) {
            val file = File(dir, relative)
            if (!file.isFile || file.length() > MAX_FILE_BYTES) return
            val key = indexedDbKeyFor(relative) ?: return
            try {
                files.put(key, file.readText())
            } catch (e: Exception) {
                Logger.w(TAG, "Could not read mirrored $relative for seed-in")
            }
        }
        add("settings.json")
        add("keybindings.json")
        File(dir, "snippets").listFiles()
            ?.filter { it.isFile && SNIPPET_NAME.matches(it.name) }
            ?.sortedBy { it.name }
            ?.forEach { add("snippets/${it.name}") }
        return JSONObject()
            .put("files", files)
            .put("restorePending", File(dir, RESTORE_PENDING).isFile)
            .toString()
    }

    /** Records that restored editor files are waiting to seed IndexedDB. */
    fun markRestorePending(home: File) {
        val dir = userDir(home)
        dir.mkdirs()
        writeAtomically(File(dir, RESTORE_PENDING)) { it.write("1".toByteArray()) }
    }

    /** The page seeded IndexedDB from the files; the restore is applied. */
    fun clearRestorePending(home: File): Boolean =
        File(userDir(home), RESTORE_PENDING).let { !it.exists() || it.delete() }
}
