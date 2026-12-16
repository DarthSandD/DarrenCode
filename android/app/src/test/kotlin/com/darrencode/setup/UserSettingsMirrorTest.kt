package com.darrencode.setup

import com.darrencode.backup.BackupArchive
import com.darrencode.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * User settings, keybindings and snippets as files: the IndexedDB snapshot
 * the page sends becomes `~/.darrencode/User/` documents, the files read
 * back for seed-in, and a backup round-trip carries them and leaves the
 * restore marker the page seeds from.
 */
class UserSettingsMirrorTest {

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
    }

    private val snapshot = JSONObject()
        .put("/User/settings.json", """{"workbench.colorTheme": "Default Dark+"}""")
        .put("/User/keybindings.json", """[{"key": "ctrl+k", "command": "workbench.action.terminal.toggleTerminal"}]""")
        .put("/User/snippets/kotlin.json", """{"log": {"prefix": "log", "body": ["println(${'$'}1)"]}}""")
        .put("/User/globalStorage/state.vscdb", "not carried")
        .put("/User/profiles/abc/settings.json", "not carried yet")
        .toString()

    @Test
    fun `migration writes the IndexedDB documents as files`(@TempDir home: File) {
        assertTrue(UserSettingsMirror.writeSnapshot(home, snapshot))

        assertEquals(
            """{"workbench.colorTheme": "Default Dark+"}""",
            File(home, ".darrencode/User/settings.json").readText(),
        )
        assertTrue(File(home, ".darrencode/User/keybindings.json").isFile)
        assertTrue(File(home, ".darrencode/User/snippets/kotlin.json").isFile)
        assertFalse(File(home, ".darrencode/User/globalStorage").exists())
        assertFalse(File(home, ".darrencode/User/profiles").exists())
    }

    @Test
    fun `files read back as the same IndexedDB entries`(@TempDir home: File) {
        assertTrue(UserSettingsMirror.writeSnapshot(home, snapshot))

        val read = JSONObject(UserSettingsMirror.readFilesJson(home))
        val files = read.getJSONObject("files")
        assertEquals(
            """{"workbench.colorTheme": "Default Dark+"}""",
            files.getString("/User/settings.json"),
        )
        assertTrue(files.has("/User/keybindings.json"))
        assertTrue(files.has("/User/snippets/kotlin.json"))
        assertFalse(read.getBoolean("restorePending"))
    }

    @Test
    fun `an empty snapshot deletes nothing`(@TempDir home: File) {
        assertTrue(UserSettingsMirror.writeSnapshot(home, snapshot))
        assertTrue(UserSettingsMirror.writeSnapshot(home, "{}"))

        assertTrue(File(home, ".darrencode/User/settings.json").isFile)
        assertTrue(File(home, ".darrencode/User/snippets/kotlin.json").isFile)
    }

    @Test
    fun `a deleted snippet is pruned by the next snapshot`(@TempDir home: File) {
        assertTrue(UserSettingsMirror.writeSnapshot(home, snapshot))
        val withoutSnippet = JSONObject()
            .put("/User/settings.json", """{"workbench.colorTheme": "Default Dark+"}""")
            .toString()
        assertTrue(UserSettingsMirror.writeSnapshot(home, withoutSnippet))

        assertFalse(File(home, ".darrencode/User/snippets/kotlin.json").exists())
        assertTrue(File(home, ".darrencode/User/settings.json").isFile)
    }

    @Test
    fun `traversal and malformed snapshots are refused`(@TempDir home: File) {
        assertFalse(UserSettingsMirror.writeSnapshot(home, "not json"))
        val traversal = JSONObject()
            .put("/User/snippets/../settings.json", "escaped")
            .put("/User/settings.json", "{}")
            .toString()
        assertTrue(UserSettingsMirror.writeSnapshot(home, traversal))
        assertEquals("{}", File(home, ".darrencode/User/settings.json").readText())
    }

    @Test
    fun `backup round-trip carries the files and leaves the restore marker`(
        @TempDir home: File,
        @TempDir restored: File,
    ) {
        assertTrue(UserSettingsMirror.writeSnapshot(home, snapshot))
        val (_, bytes) = BackupArchive.createBytes(home, "1.11.0", 1_700_000_000_000L)

        val inspection = BackupArchive.inspectBytes(bytes)
        val result = BackupArchive.restore(restored, inspection, force = false, 1_700_000_060_000L)

        assertTrue(result.restored > 0)
        assertEquals(
            """{"workbench.colorTheme": "Default Dark+"}""",
            File(restored, ".darrencode/User/settings.json").readText(),
        )
        val read = JSONObject(UserSettingsMirror.readFilesJson(restored))
        assertTrue(read.getBoolean("restorePending"))
        assertTrue(read.getJSONObject("files").has("/User/snippets/kotlin.json"))

        assertTrue(UserSettingsMirror.clearRestorePending(restored))
        assertFalse(JSONObject(UserSettingsMirror.readFilesJson(restored)).getBoolean("restorePending"))
    }
}
