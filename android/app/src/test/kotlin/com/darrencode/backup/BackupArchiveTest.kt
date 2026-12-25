package com.darrencode.backup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.GZIPOutputStream

/**
 * The backup archive format, end to end on the JVM: what is collected,
 * what is refused, and what a restore does to a home directory.
 */
class BackupArchiveTest {

    private val createdAt = 1_700_000_000_000L

    private fun write(home: File, relativePath: String, content: String, mtime: Long = createdAt - 60_000) {
        val file = File(home, relativePath)
        file.parentFile?.mkdirs()
        file.writeText(content)
        file.setLastModified(mtime)
    }

    private fun populatedHome(home: File) {
        write(home, ".darrencode/data/Machine/settings.json", """{"editor.fontSize": 14}""")
        write(home, ".darrencode/User/settings.json", """{"workbench.colorTheme": "Default Dark+"}""")
        write(home, ".darrencode/User/keybindings.json", "[]")
        write(home, ".darrencode/User/snippets/kotlin.json", """{"log": {}}""")
        write(home, ".styx/memory/notes.md", "remember this")
        write(home, ".styx/memory_inbox.jsonl", """{"note": "hi"}""")
        write(home, ".claude/CLAUDE.md", "# Rules")
        write(home, ".claude/settings.json", """{"model": "opus"}""")
        write(home, ".claude/skills/review/SKILL.md", "# Review skill")
        write(home, ".claude/skills/review/helper.py", "print('not backed up')")
        write(home, ".hermes/config.yaml", "model: qwen")
        File(home, ".darrencode/extensions/publisher.some-extension-1.0.0").mkdirs()
        File(home, ".darrencode/extensions/darrencode.darrencode-saf-bridge-1.12.8").mkdirs()
    }

    @Test
    fun `roundtrip collects the allowlist and verifies`(@TempDir home: File) {
        populatedHome(home)
        val (manifest, bytes) = BackupArchive.createBytes(home, "1.11.0", createdAt)

        val paths = manifest.files.map { it.path }
        assertTrue(".darrencode/data/Machine/settings.json" in paths)
        assertTrue(".darrencode/User/snippets/kotlin.json" in paths)
        assertTrue(".styx/memory/notes.md" in paths)
        assertTrue(".claude/skills/review/SKILL.md" in paths)
        // Only SKILL.md files travel from a skill directory.
        assertFalse(".claude/skills/review/helper.py" in paths)
        assertEquals(1, manifest.schemaVersion)
        assertEquals(createdAt, manifest.createdAtMillis)
        assertEquals(
            listOf(
                "darrencode.darrencode-saf-bridge-1.12.8",
                "publisher.some-extension-1.0.0",
            ),
            manifest.extensions,
        )

        val inspection = BackupArchive.inspectBytes(bytes)
        assertTrue(inspection.verified, inspection.problems.toString())
        assertFalse(inspection.newerSchema)
        assertEquals(
            "remember this",
            inspection.entries.getValue(".styx/memory/notes.md").toString(Charsets.UTF_8),
        )
    }

    @Test
    fun `full round trip backup wipe restore returns identical files`(
        @TempDir home: File,
        @TempDir target: File,
    ) {
        populatedHome(home)
        // A secret sitting beside allowed files must not travel.
        write(home, ".claude/settings.local.json", "{\"token\": \"do-not-back-up\"}")
        val (manifest, bytes) = BackupArchive.createBytes(home, "1.12.0", createdAt)
        val inspection = BackupArchive.inspectBytes(bytes)
        assertTrue(inspection.verified, inspection.problems.toString())
        assertTrue(inspection.entries.values.none { "do-not-back-up" in it.toString(Charsets.UTF_8) })

        // Wipe: restore into an empty home, as after a reinstall.
        val result = BackupArchive.restore(
            target, inspection, force = false, nowMillis = createdAt + 60_000,
        )
        assertEquals(manifest.files.size, result.restored)
        for (entry in manifest.files) {
            assertEquals(
                File(home, entry.path).readText(),
                File(target, entry.path).readText(),
                "restored ${entry.path} differs from the original",
            )
        }
        // Settings, keybindings, snippets and the extension list all return.
        assertTrue(File(target, ".darrencode/User/settings.json").isFile)
        assertTrue(File(target, ".darrencode/User/keybindings.json").isFile)
        assertTrue(File(target, ".darrencode/User/snippets/kotlin.json").isFile)
        assertEquals(
            listOf(
                "darrencode.darrencode-saf-bridge-1.12.8",
                "publisher.some-extension-1.0.0",
            ),
            inspection.manifest.extensions,
        )
        assertFalse(File(target, ".claude/settings.local.json").exists())
    }

    @Test
    fun `secrets inside allowed directories are excluded and named`(@TempDir home: File) {
        populatedHome(home)
        write(home, ".ssh/id_rsa", "PRIVATE KEY")
        write(home, ".darrencode/data/token", "connection-token")
        write(home, ".styx/memory/api-token.txt", "sk-live")
        write(home, ".styx/memory/credentials.json", "{}")
        write(home, ".styx/memory/cert.pem", "CERT")
        write(home, ".styx/memory/.env", "SECRET=1")
        write(home, ".claude/skills/review/secret-notes.md", "no")

        val (manifest, bytes) = BackupArchive.createBytes(home, "1.11.0", createdAt)
        val paths = manifest.files.map { it.path }
        assertFalse(paths.any { "token" in it || "credential" in it || it.endsWith(".pem") })
        assertFalse(paths.any { it.startsWith(".ssh") })
        assertTrue(manifest.skipped.any { it.path == ".styx/memory/api-token.txt" })
        assertTrue(manifest.skipped.any { it.path == ".styx/memory/credentials.json" })
        // The bytes themselves carry none of it.
        val inspection = BackupArchive.inspectBytes(bytes)
        assertTrue(inspection.entries.values.none { "sk-live" in it.toString(Charsets.UTF_8) })
    }

    @Test
    fun `secret-looking settings keys are scrubbed at any depth`(@TempDir home: File) {
        write(
            home, ".darrencode/User/settings.json",
            """{"editor.fontSize": 14, "some.apiKey": "sk-123", "nested": {"authToken": "abc", "keep": true}}""",
        )
        write(
            home, ".claude/settings.json",
            // JSONC, as VS Code settings are in the wild.
            "{\n  // a comment\n  \"model\": \"opus\",\n  \"password\": \"hunter2\",\n}\n",
        )
        val (manifest, bytes) = BackupArchive.createBytes(home, "1.11.0", createdAt)
        assertEquals(3, manifest.scrubbedKeys)
        val inspection = BackupArchive.inspectBytes(bytes)
        val user = inspection.entries.getValue(".darrencode/User/settings.json").toString(Charsets.UTF_8)
        assertFalse("sk-123" in user)
        assertFalse("abc" in user)
        assertTrue("editor.fontSize" in user)
        val claude = inspection.entries.getValue(".claude/settings.json").toString(Charsets.UTF_8)
        assertFalse("hunter2" in claude)
        assertTrue("// a comment" in claude)
    }

    @Test
    fun `a damaged archive fails its checks`(@TempDir home: File) {
        populatedHome(home)
        val (_, bytes) = BackupArchive.createBytes(home, "1.11.0", createdAt)
        // Flip a byte in the middle of the gzip stream: either the stream
        // stops reading or a checksum stops matching. Both are refusals.
        val damaged = bytes.copyOf()
        damaged[damaged.size / 2] = (damaged[damaged.size / 2] + 1).toByte()
        val refused = try {
            !BackupArchive.inspectBytes(damaged).verified
        } catch (e: BackupArchive.BackupException) {
            true
        }
        assertTrue(refused)
    }

    @Test
    fun `a tampered file fails its checksum even in a valid tar`(@TempDir home: File) {
        populatedHome(home)
        val (manifest, _) = BackupArchive.createBytes(home, "1.11.0", createdAt)
        // Rebuild an archive whose manifest is honest but whose memory file
        // was swapped after the manifest was written.
        val tampered = craftArchive(
            manifest,
            mapOf(".styx/memory/notes.md" to "forged notes!".toByteArray()),
        )
        val inspection = BackupArchive.inspectBytes(tampered)
        assertFalse(inspection.verified)
        assertTrue(inspection.problems.any { "checksum" in it })
    }

    @Test
    fun `restore dry run plans creates and overwrites`(@TempDir home: File, @TempDir target: File) {
        populatedHome(home)
        val (_, bytes) = BackupArchive.createBytes(home, "1.11.0", createdAt)
        val inspection = BackupArchive.inspectBytes(bytes)

        val freshPlan = BackupArchive.planRestore(target, inspection)
        assertEquals(inspection.manifest.files.size, freshPlan.creates)
        assertEquals(0, freshPlan.overwrites)
        assertTrue(freshPlan.byCategory.containsKey("styx"))

        // An older differing local file is an overwrite, an identical one
        // is skipped however new it is.
        write(target, ".styx/memory/notes.md", "old notes", mtime = createdAt - 120_000)
        write(target, ".claude/CLAUDE.md", "# Rules", mtime = createdAt + 120_000)
        val plan = BackupArchive.planRestore(target, inspection)
        assertEquals(1, plan.overwrites)
        assertTrue(plan.newerLocal.isEmpty())
    }

    @Test
    fun `restore refuses newer local files unless forced, and keeps a rollback copy`(
        @TempDir home: File,
        @TempDir target: File,
    ) {
        populatedHome(home)
        val (_, bytes) = BackupArchive.createBytes(home, "1.11.0", createdAt)
        val inspection = BackupArchive.inspectBytes(bytes)
        write(target, ".styx/memory/notes.md", "newer local notes", mtime = createdAt + 60_000)

        val plan = BackupArchive.planRestore(target, inspection)
        assertEquals(listOf(".styx/memory/notes.md"), plan.newerLocal)
        assertThrows(BackupArchive.BackupException::class.java) {
            BackupArchive.restore(target, inspection, force = false, nowMillis = createdAt + 120_000)
        }
        assertEquals("newer local notes", File(target, ".styx/memory/notes.md").readText())

        val result = BackupArchive.restore(target, inspection, force = true, nowMillis = createdAt + 120_000)
        assertEquals("remember this", File(target, ".styx/memory/notes.md").readText())
        assertEquals("# Rules", File(target, ".claude/CLAUDE.md").readText())
        assertTrue(result.restored > 0)
        val rollback = File(result.rollbackDir, "previous/.styx/memory/notes.md")
        assertEquals("newer local notes", rollback.readText())
    }

    @Test
    fun `a newer schema is reported and refused`(@TempDir home: File) {
        populatedHome(home)
        val (manifest, _) = BackupArchive.createBytes(home, "9.9.9", createdAt)
        val future = manifest.copy(schemaVersion = BackupArchive.SCHEMA_VERSION + 1)
        val bytes = craftArchive(future, emptyMap(), includeManifestFiles = true, home = home)
        val inspection = BackupArchive.inspectBytes(bytes)
        assertTrue(inspection.newerSchema)
        assertThrows(BackupArchive.BackupException::class.java) {
            BackupArchive.restore(home, inspection, force = true, nowMillis = createdAt)
        }
    }

    @Test
    fun `path traversal entries are refused`(@TempDir home: File) {
        val manifest = BackupArchive.Manifest(
            schemaVersion = 1,
            appVersion = "1.11.0",
            createdAtMillis = createdAt,
            files = listOf(
                BackupArchive.ManifestFile(
                    path = "../outside.txt",
                    sha256 = BackupArchive.sha256Hex("evil".toByteArray()),
                    size = 4,
                    category = "editor",
                    mtimeMillis = createdAt,
                )
            ),
            extensions = emptyList(),
            skipped = emptyList(),
            scrubbedKeys = 0,
        )
        val bytes = craftArchive(manifest, mapOf("../outside.txt" to "evil".toByteArray()))
        val inspection = BackupArchive.inspectBytes(bytes)
        assertFalse(inspection.verified)
        assertTrue(inspection.problems.any { "unsafe path" in it })
        assertThrows(BackupArchive.BackupException::class.java) {
            BackupArchive.restore(home, inspection, force = true, nowMillis = createdAt)
        }
        assertFalse(File(home.parentFile, "outside.txt").exists())
    }

    @Test
    fun `prune keeps the newest backups and nothing else`() {
        val names = listOf(
            "darrencode-backup-20261201-090000.tar.gz",
            "darrencode-backup-20261203-090000.tar.gz",
            "darrencode-backup-20261202-090000.tar.gz",
            "notes.txt",
            "styxroom-backup-20261204.tar.gz",
        )
        assertEquals(
            listOf("darrencode-backup-20261201-090000.tar.gz"),
            BackupArchive.backupsToPrune(names, keep = 2),
        )
        assertTrue(BackupArchive.backupsToPrune(names, keep = 5).isEmpty())
        assertEquals(2, BackupArchive.backupsToPrune(names, keep = 1).size)
    }

    @Test
    fun `archive names sort chronologically`() {
        val earlier = BackupArchive.archiveName(createdAt)
        val later = BackupArchive.archiveName(createdAt + 3_600_000)
        assertTrue(earlier < later)
        assertTrue(BackupArchive.isArchiveName(earlier))
    }

    @Test
    fun `the launch schedule rule`() {
        val now = createdAt
        assertFalse(backupDueOnLaunch(BackupSchedule.MANUAL, 0, now, now))
        assertTrue(backupDueOnLaunch(BackupSchedule.DAILY, 0, 0, now))
        assertFalse(backupDueOnLaunch(BackupSchedule.DAILY, now - 3_600_000, 0, now))
        assertTrue(backupDueOnLaunch(BackupSchedule.DAILY, now - DAY_MILLIS, 0, now))
        assertFalse(backupDueOnLaunch(BackupSchedule.ON_CHANGE, now, now - 1, now))
        assertTrue(backupDueOnLaunch(BackupSchedule.ON_CHANGE, now, now + 1, now))
    }


    // -- Passphrase encryption --------------------------------------------------

    private val passphrase = "correct horse battery staple".toCharArray()

    @Test
    fun `encrypted roundtrip wraps the archive and restores`(
        @TempDir home: File,
        @TempDir target: File,
    ) {
        populatedHome(home)
        val (manifest, bytes) = BackupArchive.createBytes(home, "1.11.0", createdAt, passphrase)
        assertTrue(manifest.encrypted)
        assertTrue(BackupArchive.isEncrypted(bytes))
        // The envelope header is plain, the payload is not.
        val header = bytes.toString(Charsets.UTF_8).lineSequence().take(2).joinToString("\n")
        assertTrue(header.startsWith("DCBKENC1\n{\"version\":1,"), header)
        assertTrue("\"kdf\":\"PBKDF2-HMAC-SHA256\"" in header, header)
        assertTrue("\"iterations\":600000" in header, header)
        assertTrue("\"cipher\":\"AES-256-GCM\"" in header, header)
        assertFalse("remember this" in bytes.toString(Charsets.UTF_8))

        val inspection = BackupArchive.inspectBytes(bytes, passphrase)
        assertTrue(inspection.verified, inspection.problems.toString())
        assertTrue(inspection.manifest.encrypted)
        assertEquals(
            "remember this",
            inspection.entries.getValue(".styx/memory/notes.md").toString(Charsets.UTF_8),
        )
        val result = BackupArchive.restore(target, inspection, force = false, nowMillis = createdAt)
        assertTrue(result.restored > 0)
        assertEquals("remember this", File(target, ".styx/memory/notes.md").readText())
    }

    @Test
    fun `encrypted archive without a passphrase asks for one`(@TempDir home: File) {
        populatedHome(home)
        val (_, bytes) = BackupArchive.createBytes(home, "1.11.0", createdAt, passphrase)
        assertThrows(BackupArchive.PassphraseRequiredException::class.java) {
            BackupArchive.inspectBytes(bytes)
        }
        assertThrows(BackupArchive.PassphraseRequiredException::class.java) {
            BackupArchive.inspectBytes(bytes, CharArray(0))
        }
    }

    @Test
    fun `wrong passphrase is refused cleanly`(@TempDir home: File) {
        populatedHome(home)
        val (_, bytes) = BackupArchive.createBytes(home, "1.11.0", createdAt, passphrase)
        val error = assertThrows(BackupArchive.WrongPassphraseException::class.java) {
            BackupArchive.inspectBytes(bytes, "wrong passphrase".toCharArray())
        }
        assertEquals("Wrong passphrase, or the backup is damaged", error.message)
    }

    @Test
    fun `tampered ciphertext is refused`(@TempDir home: File) {
        populatedHome(home)
        val (_, bytes) = BackupArchive.createBytes(home, "1.11.0", createdAt, passphrase)
        val tampered = bytes.copyOf()
        tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 1).toByte()
        assertThrows(BackupArchive.WrongPassphraseException::class.java) {
            BackupArchive.inspectBytes(tampered, passphrase)
        }
    }

    @Test
    fun `tampered header is refused through the AAD`(@TempDir home: File) {
        populatedHome(home)
        val (_, bytes) = BackupArchive.createBytes(home, "1.11.0", createdAt, passphrase)
        // One more PBKDF2 iteration than the writer used. The derived key
        // changes and the header no longer matches the AAD; either way
        // authentication must fail.
        // Byte-level edit: the ciphertext after the header is not text.
        val tampered = bytes.copyOf()
        val needle = "\"iterations\":600000".toByteArray(Charsets.UTF_8)
        val at = (0..tampered.size - needle.size).first { start ->
            needle.indices.all { tampered[start + it] == needle[it] }
        }
        tampered[at + needle.size - 1] = '1'.code.toByte()
        assertThrows(BackupArchive.WrongPassphraseException::class.java) {
            BackupArchive.inspectBytes(tampered, passphrase)
        }
    }

    @Test
    fun `plain archives still inspect, and ignore a passphrase`(@TempDir home: File) {
        populatedHome(home)
        val (manifest, bytes) = BackupArchive.createBytes(home, "1.11.0", createdAt)
        assertFalse(manifest.encrypted)
        assertFalse(BackupArchive.isEncrypted(bytes))
        assertTrue(BackupArchive.inspectBytes(bytes).verified)
        val withPassphrase = BackupArchive.inspectBytes(bytes, passphrase)
        assertTrue(withPassphrase.verified)
        assertFalse(withPassphrase.manifest.encrypted)
    }

    @Test
    fun `secrets stay out of the encrypted archive`(@TempDir home: File) {
        populatedHome(home)
        write(home, ".styx/memory/api-token.txt", "sk-live-planted-secret")
        write(
            home, ".darrencode/User/settings.json",
            """{"editor.fontSize": 14, "some.apiKey": "sk-settings-secret"}""",
        )
        val (_, bytes) = BackupArchive.createBytes(home, "1.11.0", createdAt, passphrase)
        val asText = bytes.toString(Charsets.UTF_8)
        assertFalse("sk-live-planted-secret" in asText)
        assertFalse("sk-settings-secret" in asText)
        val inspection = BackupArchive.inspectBytes(bytes, passphrase)
        assertTrue(inspection.entries.values.none {
            "sk-live-planted-secret" in it.toString(Charsets.UTF_8) ||
                "sk-settings-secret" in it.toString(Charsets.UTF_8)
        })
    }

    @Test
    fun `encrypted names are archive names and prune with plain ones`() {
        assertTrue(BackupArchive.isArchiveName("darrencode-backup-20261213-093015.tar.gz"))
        assertTrue(BackupArchive.isArchiveName("darrencode-backup-20261213-093015.tar.gz.enc"))
        assertFalse(BackupArchive.isArchiveName("darrencode-backup-20261213-093015.enc"))
        assertFalse(BackupArchive.isArchiveName("notes.tar.gz.enc"))
        assertTrue(BackupArchive.archiveName(createdAt, encrypted = true).endsWith(".tar.gz.enc"))
        assertTrue(BackupArchive.archiveName(createdAt).endsWith(".tar.gz"))
        // Mixed plain and encrypted names prune in chronological order.
        val names = listOf(
            "darrencode-backup-20261201-090000.tar.gz.enc",
            "darrencode-backup-20261203-090000.tar.gz",
            "darrencode-backup-20261202-090000.tar.gz.enc",
        )
        assertEquals(
            listOf("darrencode-backup-20261201-090000.tar.gz.enc"),
            BackupArchive.backupsToPrune(names, keep = 2),
        )
    }

    @Test
    fun `an empty passphrase never silently writes a plain archive`(@TempDir home: File) {
        populatedHome(home)
        assertThrows(BackupArchive.BackupException::class.java) {
            BackupArchive.createBytes(home, "1.11.0", createdAt, CharArray(0))
        }
    }

    @Test
    fun `key derivation matches the PBKDF2-HMAC-SHA256 vector`() {
        // The published password/salt vector, also what Python hashlib
        // and the JCE produce; this pins the UTF-8 contract.
        val key = BackupArchive.deriveKey(
            "password".toCharArray(), "salt".toByteArray(Charsets.UTF_8), 1,
        )
        assertEquals(
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            key.joinToString("") { "%02x".format(it) },
        )
    }

    /**
     * Builds an archive by hand around a given manifest, for the cases
     * [BackupArchive.createBytes] would never produce. Entries come from
     * [overrides], or from [home] when [includeManifestFiles] is set.
     */
    private fun craftArchive(
        manifest: BackupArchive.Manifest,
        overrides: Map<String, ByteArray>,
        includeManifestFiles: Boolean = false,
        home: File? = null,
    ): ByteArray {
        val buffer = ByteArrayOutputStream()
        GZIPOutputStream(buffer).use { gzip ->
            writeEntry(gzip, BackupArchive.MANIFEST_NAME, BackupArchive.manifestToJson(manifest).toByteArray())
            val paths = if (includeManifestFiles) {
                manifest.files.map { it.path }
            } else {
                overrides.keys.toList()
            }
            for (path in paths) {
                val content = overrides[path]
                    ?: home?.let { File(it, path).takeIf { f -> f.isFile }?.readBytes() }
                    ?: ByteArray(0)
                writeEntry(gzip, path, content)
            }
            gzip.write(ByteArray(1024))
        }
        return buffer.toByteArray()
    }

    private fun writeEntry(out: java.io.OutputStream, name: String, content: ByteArray) {
        val header = ByteArray(512)
        fun put(offset: Int, length: Int, value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            System.arraycopy(bytes, 0, header, offset, minOf(bytes.size, length))
        }
        fun putOctal(offset: Int, length: Int, value: Long) {
            put(offset, length - 1, value.toString(8).padStart(length - 1, '0'))
        }
        put(0, 100, name)
        putOctal(100, 8, 0b110100100)
        putOctal(124, 12, content.size.toLong())
        putOctal(136, 12, createdAt / 1000)
        header[156] = '0'.code.toByte()
        put(257, 6, "ustar")
        put(263, 2, "00")
        for (i in 148 until 156) header[i] = ' '.code.toByte()
        put(148, 6, header.sumOf { it.toInt() and 0xFF }.toString(8).padStart(6, '0'))
        header[155] = ' '.code.toByte()
        out.write(header)
        out.write(content)
        val padding = (512 - content.size % 512) % 512
        if (padding > 0) out.write(ByteArray(padding))
    }
}
