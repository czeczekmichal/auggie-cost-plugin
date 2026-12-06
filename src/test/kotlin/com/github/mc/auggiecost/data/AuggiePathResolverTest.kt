package com.github.mc.auggiecost.data

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class AuggiePathResolverTest {
    private val resolver = AuggiePathResolver()

    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `resolves custom sessions path directly and expands dot-augment parent`() {
        val direct = Files.createDirectories(tempDir.resolve("custom-sessions"))
        assertEquals(listOf(direct.toRealPath()), resolver.resolveRoots(direct.toString()))

        val dotAugment = Files.createDirectories(tempDir.resolve(".augment"))
        val childSessions = Files.createDirectories(dotAugment.resolve("sessions-v2"))
        assertEquals(listOf(childSessions.toRealPath()), resolver.resolveRoots(dotAugment.toString()))

        val homeRoot = Files.createDirectories(tempDir.resolve("fake-home/.augment/sessions-v2"))
        val homeEnv = PathEnvironment(userHome = tempDir.resolve("fake-home").toString(), osName = "Linux", env = emptyMap())
        assertEquals(listOf(homeRoot.toRealPath()), resolver.resolveRoots("~/.augment/sessions-v2", homeEnv))

        val missing = tempDir.resolve("does-not-exist")
        assertTrue(resolver.resolveRoots(missing.toString(), homeEnv).isEmpty())

        val regularFile = Files.writeString(tempDir.resolve("not-a-dir"), "x")
        assertTrue(resolver.resolveRoots(regularFile.toString(), homeEnv).isEmpty())
    }

    @Test
    fun `auto-detects primary env overrides and OS fallback roots deduplicated`() {
        val userHome = Files.createDirectories(tempDir.resolve("home"))
        val augmentHome = Files.createDirectories(tempDir.resolve("env-home"))
        val augmentDataDir = Files.createDirectories(tempDir.resolve("env-data"))
        val localAppData = Files.createDirectories(tempDir.resolve("local-appdata"))
        val appData = Files.createDirectories(tempDir.resolve("appdata"))
        val xdgDataHome = Files.createDirectories(tempDir.resolve("xdg-data"))

        val primary = Files.createDirectories(userHome.resolve(".augment/sessions-v2"))
        val homeFallback = Files.createDirectories(userHome.resolve("augment/sessions-v2"))
        val envHomeSessions = Files.createDirectories(augmentHome.resolve("sessions-v2"))
        val envDataSessions = Files.createDirectories(augmentDataDir.resolve("sessions-v2"))
        val winLocal1 = Files.createDirectories(localAppData.resolve("augment/sessions-v2"))
        val winLocal2 = Files.createDirectories(localAppData.resolve(".augment/sessions-v2"))
        val winRoaming = Files.createDirectories(appData.resolve("augment/sessions-v2"))
        val macFallback = Files.createDirectories(userHome.resolve("Library/Application Support/augment/sessions-v2"))
        val xdgFallback = Files.createDirectories(xdgDataHome.resolve("augment/sessions-v2"))

        val macEnv = PathEnvironment(
            userHome = userHome.toString(),
            osName = "Mac OS X",
            env = mapOf(
                "USERPROFILE" to userHome.toString(), // overlaps userHome, should deduplicate
                "AUGMENT_HOME" to augmentHome.toString(),
                "AUGMENT_DATA_DIR" to augmentDataDir.toString(),
                "LOCALAPPDATA" to localAppData.toString(),
                "APPDATA" to appData.toString(),
                "XDG_DATA_HOME" to xdgDataHome.toString(),
            ),
        )

        val roots = resolver.resolveRoots(environment = macEnv)
        assertEquals(
            listOf(
                primary.toRealPath(),
                envHomeSessions.toRealPath(),
                envDataSessions.toRealPath(),
                homeFallback.toRealPath(),
                winLocal1.toRealPath(),
                winLocal2.toRealPath(),
                winRoaming.toRealPath(),
                macFallback.toRealPath(),
                xdgFallback.toRealPath(),
            ),
            roots,
        )

        val linuxUserHome = Files.createDirectories(tempDir.resolve("linux-home"))
        val linuxDefaultXdg = Files.createDirectories(linuxUserHome.resolve(".local/share/augment/sessions-v2"))
        val linuxEnv = PathEnvironment(
            userHome = linuxUserHome.toString(),
            osName = "Linux",
            env = emptyMap(),
        )
        assertEquals(listOf(linuxDefaultXdg.toRealPath()), resolver.resolveRoots(environment = linuxEnv))
    }

    @Test
    fun `discoverSessionFiles walks nested subdirectories skips OS metadata and deduplicates`() {
        val root = Files.createDirectories(tempDir.resolve("sessions-v2"))
        val proj = Files.createDirectories(root.resolve("--C--Users--Proj---"))
        val sub = Files.createDirectories(proj.resolve("subagents"))

        val f1 = Files.writeString(proj.resolve("session-1.jsonl"), "{}")
        val f2 = Files.writeString(proj.resolve("extensionless-log"), "{}")
        val f3 = Files.writeString(sub.resolve("child.json"), "{}")

        Files.writeString(root.resolve(".DS_Store"), "junk")
        Files.writeString(proj.resolve("Thumbs.db"), "junk")
        Files.writeString(sub.resolve("DESKTOP.INI"), "junk")

        // Pass duplicate root to verify deduplication
        val files = resolver.discoverSessionFiles(listOf(root, root))
        assertEquals(
            listOf(f1.toRealPath(), f2.toRealPath(), f3.toRealPath()).sortedBy { it.toString() },
            files,
        )
    }
}
