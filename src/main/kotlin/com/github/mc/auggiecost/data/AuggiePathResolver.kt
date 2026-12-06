package com.github.mc.auggiecost.data

import com.intellij.openapi.diagnostic.Logger
import java.io.IOException
import java.nio.file.FileSystem
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale

/**
 * Abstracts filesystem/environment inputs for [AuggiePathResolver] so root detection can be
 * verified deterministically across Windows, macOS, and Linux configurations in tests.
 */
data class PathEnvironment(
    val userHome: String = System.getProperty("user.home").orEmpty(),
    val osName: String = System.getProperty("os.name").orEmpty(),
    val env: Map<String, String> = System.getenv(),
    val fileSystem: FileSystem = FileSystems.getDefault(),
)

/**
 * Resolves local Auggie `sessions-v2` root directories and discovers session log files under them.
 */
class AuggiePathResolver(
    private val defaultEnvironment: PathEnvironment = PathEnvironment(),
) {
    /**
     * Resolves existing, canonicalized, deduplicated `sessions-v2` roots.
     *
     * When [customSessionsPath] is non-blank, only that path is used (if it exists as a directory;
     * if it points to a `.augment`/`augment` parent directory whose `sessions-v2` child exists,
     * that child is preferred). Otherwise auto-detects standard platform and environment overrides.
     */
    fun resolveRoots(
        customSessionsPath: String? = null,
        environment: PathEnvironment = defaultEnvironment,
    ): List<Path> {
        val custom = customSessionsPath?.trim()?.takeIf { it.isNotEmpty() }
        if (custom != null) {
            return resolveCustomRoot(custom, environment)
        }

        val candidates = buildCandidateRoots(environment)
        val resolved = LinkedHashSet<Path>()
        for (candidate in candidates) {
            canonicalizeExistingDir(candidate)?.let { resolved.add(it) }
        }
        return resolved.toList()
    }

    /**
     * Discovers all regular session files under [roots], skipping OS metadata junk files and
     * deduplicating canonical paths.
     */
    fun discoverSessionFiles(roots: List<Path>): List<Path> {
        if (roots.isEmpty()) return emptyList()

        val discovered = LinkedHashSet<Path>()
        for (root in roots) {
            if (!Files.isDirectory(root)) continue
            try {
                Files.walkFileTree(
                    root,
                    object : SimpleFileVisitor<Path>() {
                        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                            if (Files.isRegularFile(file) && !isOsMetadataFile(file)) {
                                canonicalizeExistingFile(file)?.let { discovered.add(it) }
                            }
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                            LOG.debug("Skipping inaccessible path during session discovery: $file (${exc.message})", exc)
                            return FileVisitResult.CONTINUE
                        }
                    },
                )
            } catch (ex: IOException) {
                LOG.warn("Failed walking session root $root: ${ex.message}", ex)
            }
        }

        return discovered.sortedBy { it.toString() }
    }

    private fun resolveCustomRoot(custom: String, environment: PathEnvironment): List<Path> {
        val expanded = expandHomePrefix(custom, environment) ?: return emptyList()
        val dir = canonicalizeExistingDir(expanded) ?: return emptyList()

        val dirName = dir.fileName?.toString()?.lowercase(Locale.ROOT)
        if (dirName == ".augment" || dirName == "augment") {
            val childSessionsV2 = dir.resolve(SESSIONS_V2)
            canonicalizeExistingDir(childSessionsV2)?.let { return listOf(it) }
        }

        return listOf(dir)
    }

    private fun expandHomePrefix(rawPath: String, environment: PathEnvironment): Path? {
        val fs = environment.fileSystem
        return try {
            when {
                rawPath == "~" -> nonBlankPath(environment.userHome, fs)
                rawPath.startsWith("~/") || rawPath.startsWith("~\\") -> {
                    val home = nonBlankPath(environment.userHome, fs) ?: return null
                    home.resolve(rawPath.substring(2))
                }
                else -> fs.getPath(rawPath)
            }
        } catch (ex: IllegalArgumentException) {
            LOG.debug("Invalid custom sessions path '$rawPath': ${ex.message}", ex)
            null
        }
    }

    private fun buildCandidateRoots(environment: PathEnvironment): List<Path> {
        val fs = environment.fileSystem
        val env = environment.env
        val candidates = mutableListOf<Path>()
        val userHomePath = nonBlankPath(environment.userHome, fs)

        // Primary path: <userHome>/.augment/sessions-v2 and %USERPROFILE%\.augment\sessions-v2
        if (userHomePath != null) {
            candidates.add(userHomePath.resolve(".augment").resolve(SESSIONS_V2))
        }
        nonBlankPath(env["USERPROFILE"], fs)?.let { profilePath ->
            candidates.add(profilePath.resolve(".augment").resolve(SESSIONS_V2))
        }

        // Environment overrides
        nonBlankPath(env["AUGMENT_HOME"], fs)?.let { augmentHome ->
            candidates.add(augmentHome.resolve(SESSIONS_V2))
        }
        nonBlankPath(env["AUGMENT_DATA_DIR"], fs)?.let { augmentDataDir ->
            candidates.add(augmentDataDir.resolve(SESSIONS_V2))
        }

        // Home fallback without leading dot
        if (userHomePath != null) {
            candidates.add(userHomePath.resolve("augment").resolve(SESSIONS_V2))
        }

        // Windows AppData fallbacks
        nonBlankPath(env["LOCALAPPDATA"], fs)?.let { localAppData ->
            candidates.add(localAppData.resolve("augment").resolve(SESSIONS_V2))
            candidates.add(localAppData.resolve(".augment").resolve(SESSIONS_V2))
        }
        nonBlankPath(env["APPDATA"], fs)?.let { appData ->
            candidates.add(appData.resolve("augment").resolve(SESSIONS_V2))
        }

        // macOS Application Support fallback
        if (isMacOs(environment.osName) && userHomePath != null) {
            candidates.add(
                userHomePath.resolve("Library")
                    .resolve("Application Support")
                    .resolve("augment")
                    .resolve(SESSIONS_V2),
            )
        }

        // Linux / XDG data home fallback
        val xdgOverride = nonBlankPath(env["XDG_DATA_HOME"], fs)
        if (xdgOverride != null) {
            candidates.add(xdgOverride.resolve("augment").resolve(SESSIONS_V2))
        } else if (!isWindows(environment.osName) && !isMacOs(environment.osName) && userHomePath != null) {
            candidates.add(
                userHomePath.resolve(".local")
                    .resolve("share")
                    .resolve("augment")
                    .resolve(SESSIONS_V2),
            )
        }

        return candidates
    }

    private fun nonBlankPath(raw: String?, fs: FileSystem): Path? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            fs.getPath(trimmed)
        } catch (ex: IllegalArgumentException) {
            LOG.debug("Ignoring invalid path candidate '$trimmed': ${ex.message}", ex)
            null
        }
    }

    private fun canonicalizeExistingDir(path: Path): Path? {
        return try {
            if (Files.isDirectory(path)) path.toRealPath() else null
        } catch (ex: IOException) {
            LOG.debug("Skipping inaccessible directory candidate $path: ${ex.message}", ex)
            null
        }
    }

    private fun canonicalizeExistingFile(path: Path): Path? {
        return try {
            if (Files.isRegularFile(path)) path.toRealPath() else null
        } catch (ex: IOException) {
            LOG.debug("Skipping inaccessible session file $path: ${ex.message}", ex)
            null
        }
    }

    companion object {
        private val LOG = Logger.getInstance(AuggiePathResolver::class.java)
        private const val SESSIONS_V2 = "sessions-v2"
        private val OS_METADATA_FILENAMES = setOf(
            ".ds_store",
            "thumbs.db",
            "desktop.ini",
        )

        fun isOsMetadataFile(path: Path): Boolean {
            val fileName = path.fileName?.toString()?.lowercase(Locale.ROOT) ?: return false
            return fileName in OS_METADATA_FILENAMES
        }

        private fun isWindows(osName: String): Boolean =
            osName.lowercase(Locale.ROOT).contains("win")

        private fun isMacOs(osName: String): Boolean {
            val lower = osName.lowercase(Locale.ROOT)
            return lower.contains("mac") || lower.contains("darwin")
        }
    }
}
