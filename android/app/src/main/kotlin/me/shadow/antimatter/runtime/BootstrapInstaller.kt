package me.shadow.antimatter.runtime

import android.content.Context
import android.system.Os
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

sealed interface BootstrapInstallResult {
    data class Success(
        val sha256: String,
        val upgraded: Boolean = false,
    ) : BootstrapInstallResult

    data class Failure(
        val message: String,
        val upgrading: Boolean = false,
    ) : BootstrapInstallResult
}

/**
 * Installs the bundled bootstrap-aarch64.zip into the fixed userland prefix.
 *
 * The archive is verified against its bundled SHA-256 sidecar, extracted into
 * a fresh staging directory, then swapped into place. The previous prefix is
 * kept aside until a smoke test succeeds; on failure the previous prefix is
 * restored (rollback) and the caller can retry.
 */
class BootstrapInstaller(private val context: Context) {

    /** Returns the installed userland if the on-disk marker matches the bundled archive. */
    fun checkInstalled(): BootstrapInstallResult.Success? {
        if (!Userland.isSupportedAbi()) return null
        return try {
            val expected = readExpectedSha256()
            val marker = File(Userland.MARKER_PATH)
            if (!marker.isFile) return null
            val recorded = marker.readText(StandardCharsets.UTF_8).trim().lowercase()
            if (recorded != expected) return null
            ensureRuntimeDirs()
            if (!requiredRuntimePathsPresent()) return null
            BootstrapInstallResult.Success(expected)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * True when a previous prefix or install marker exists. Used to distinguish
     * an in-place userland upgrade (which preserves files/home) from a fresh
     * first-run install for progress wording.
     */
    fun hasExistingUserland(): Boolean {
        if (File(Userland.MARKER_PATH).isFile) return true
        return Files.exists(Userland.prefixDir().toPath(), LinkOption.NOFOLLOW_LINKS)
    }

    /**
     * Verifies, extracts and installs (or upgrades) the userland. Blocking;
     * call from an IO dispatcher. [onProgress] receives a fraction in 0..1 and
     * a phase label. files/home and projects are never touched by the swap.
     */
    fun install(
        upgrading: Boolean = false,
        onProgress: (Float, String) -> Unit,
    ): BootstrapInstallResult {
        if (!Userland.isSupportedAbi()) {
            return BootstrapInstallResult.Failure(
                "Unsupported ABI: bootstrap userland requires ${Userland.REQUIRED_ABI}"
            )
        }

        val filesDir = Userland.filesDir()
        val prefixDir = Userland.prefixDir()
        val stagingDir = File(filesDir, "usr.staging")
        val oldDir = File(filesDir, "usr.old")
        val tempZip = File(filesDir, ".bootstrap-aarch64.zip.tmp")
        var stagingExists = false

        try {
            if (!filesDir.exists() && !filesDir.mkdirs()) {
                throw IOException("Cannot create ${filesDir.absolutePath}")
            }
            onProgress(
                0.02f,
                if (upgrading) "Preparing userland upgrade" else "Checking bundled archive",
            )
            val expectedSha = readExpectedSha256()

            // Recover if a previous attempt was interrupted between swap steps.
            if (!Files.exists(prefixDir.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                Files.exists(oldDir.toPath(), LinkOption.NOFOLLOW_LINKS)
            ) {
                Files.move(oldDir.toPath(), prefixDir.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
            deleteTree(stagingDir)
            tempZip.delete()

            onProgress(0.05f, "Verifying SHA-256")
            val actualSha = copyAssetAndHash(Userland.ARCHIVE_ASSET, tempZip)
            if (actualSha != expectedSha) {
                throw IOException("SHA-256 mismatch: expected $expectedSha, got $actualSha")
            }

            onProgress(0.10f, "Extracting userland")
            if (!stagingDir.mkdir()) {
                throw IOException("Cannot create staging directory ${stagingDir.absolutePath}")
            }
            Os.chmod(stagingDir.absolutePath, MODE_DIR)
            stagingExists = true
            val extracted = extractArchive(tempZip, stagingDir, onProgress)

            onProgress(0.66f, "Applying permissions and directories")
            applyPermissionsAndSymlinks(stagingDir, extracted)

            ensureDirectory0700(File(stagingDir, "tmp"))
            ensureDirectory0700(Userland.homeDir())
            ensureDirectory0700(Userland.projectsDir())

            onProgress(
                0.72f,
                if (upgrading) "Preserving installed packages" else "Preparing userland",
            )
            UserlandPreserver.preserveExtraPackages(prefixDir, stagingDir)

            onProgress(0.78f, if (upgrading) "Upgrading userland" else "Installing userland")
            deleteTree(oldDir)
            var backedUp = false
            if (Files.exists(prefixDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                Files.move(prefixDir.toPath(), oldDir.toPath(), StandardCopyOption.ATOMIC_MOVE)
                backedUp = true
            }
            try {
                Files.move(stagingDir.toPath(), prefixDir.toPath(), StandardCopyOption.ATOMIC_MOVE)
                stagingExists = false
            } catch (e: Exception) {
                if (backedUp && !Files.exists(prefixDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    runCatching {
                        Files.move(oldDir.toPath(), prefixDir.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    }
                }
                throw e
            }

            onProgress(0.84f, "Running smoke test")
            val smokeFailure = runSmokeTest()
            if (smokeFailure != null) {
                runCatching { deleteTree(prefixDir) }
                if (backedUp) {
                    runCatching {
                        Files.move(oldDir.toPath(), prefixDir.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    }
                }
                throw IOException("Smoke test failed: $smokeFailure")
            }

            deleteTree(oldDir)
            writeMarker(expectedSha)
            onProgress(1.0f, if (upgrading) "Userland upgraded" else "Userland ready")
            return BootstrapInstallResult.Success(expectedSha, upgraded = upgrading)
        } catch (e: Exception) {
            if (stagingExists) {
                runCatching { deleteTree(stagingDir) }
            }
            val message = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            return BootstrapInstallResult.Failure(message, upgrading = upgrading)
        } finally {
            tempZip.delete()
        }
    }

    private fun readExpectedSha256(): String {
        val text = context.assets.open(Userland.SHA256_ASSET).use { input ->
            String(input.readBytes(), StandardCharsets.UTF_8)
        }
        val tokens = text.trim().split(Regex("\\s+"))
        if (tokens.size < 2 || tokens[1] != Userland.ARCHIVE_ASSET) {
            throw IOException("Malformed checksum asset")
        }
        val sha = tokens[0].lowercase()
        if (!SHA256_RE.matches(sha)) {
            throw IOException("Invalid SHA-256 checksum asset")
        }
        return sha
    }

    private fun copyAssetAndHash(assetName: String, destination: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        context.assets.open(assetName).use { input ->
            FileOutputStream(destination).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                }
            }
        }
        return digest.digest().joinToString("") { byte ->
            (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
    }

    private fun extractArchive(
        zipFile: File,
        stagingRoot: File,
        onProgress: (Float, String) -> Unit,
    ): ExtractedArchive {
        val entries = ArrayList<ZipEntry>()
        val metadata = LinkedHashMap<String, String>()
        val files = LinkedHashSet<String>()
        var totalBytes = 0L

        ZipFile(zipFile).use { zip ->
            val enumeration = zip.entries()
            while (enumeration.hasMoreElements()) {
                entries.add(enumeration.nextElement())
            }
            for (entry in entries) {
                if (!entry.isDirectory && entry.name !in METADATA_FILES) {
                    if (entry.size > MAX_ENTRY_BYTES) {
                        throw IOException("Archive entry too large: ${entry.name}")
                    }
                    if (entry.size > 0) totalBytes += entry.size
                }
            }
            if (totalBytes <= 0L) totalBytes = 1L

            var extractedBytes = 0L
            var lastReported = 0.10f
            for (entry in entries) {
                val name = entry.name
                if (entry.isDirectory || name.endsWith("/")) {
                    throw IOException("Unexpected directory entry in archive: $name")
                }
                if (name in METADATA_FILES) {
                    if (metadata.containsKey(name)) {
                        throw IOException("Duplicate archive entry: $name")
                    }
                    val bytes = zip.getInputStream(entry).use { readLimited(it, MAX_METADATA_BYTES) }
                    metadata[name] = String(bytes, StandardCharsets.UTF_8)
                    continue
                }
                validateRelativePath(name)
                if (!files.add(name)) {
                    throw IOException("Duplicate archive entry: $name")
                }
                val destination = File(stagingRoot, name)
                val relativeParent = name.substringBeforeLast('/', "")
                ensureDirectories(stagingRoot, relativeParent)
                zip.getInputStream(entry).use { input ->
                    FileOutputStream(destination).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var entryBytes = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            entryBytes += read
                            if (entryBytes > MAX_ENTRY_BYTES) {
                                throw IOException("Archive entry exceeds size limit: $name")
                            }
                            extractedBytes += read
                            if (extractedBytes > MAX_TOTAL_BYTES) {
                                throw IOException("Archive payload exceeds size limit")
                            }
                            output.write(buffer, 0, read)
                            val ratio = (extractedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                            val fraction = 0.10f + 0.55f * ratio
                            if (fraction >= lastReported + 0.01f) {
                                lastReported = fraction
                                onProgress(fraction, "Extracting userland")
                            }
                        }
                    }
                }
            }
        }

        val permissionsText = metadata["PERMISSIONS.txt"]
            ?: throw IOException("Archive is missing PERMISSIONS.txt")
        val symlinksText = metadata["SYMLINKS.txt"]
            ?: throw IOException("Archive is missing SYMLINKS.txt")
        val directoriesText = metadata["DIRECTORIES.txt"]
            ?: throw IOException("Archive is missing DIRECTORIES.txt")
        val permissions = parsePermissions(permissionsText, files)
        val symlinks = parseSymlinks(symlinksText, files)
        val directories = parseDirectories(directoriesText, files, symlinks)
        return ExtractedArchive(
            files = files,
            permissions = permissions,
            symlinks = symlinks,
            directories = directories,
        )
    }

    private fun parsePermissions(text: String, extractedFiles: Set<String>): Map<String, Int> {
        val modes = LinkedHashMap<String, Int>()
        for (raw in text.split('\n')) {
            val line = raw.trimEnd('\r')
            if (line.isEmpty()) continue
            val match = PERMISSIONS_LINE.matchEntire(line)
                ?: throw IOException("Malformed PERMISSIONS.txt line: $line")
            val mode = match.groupValues[1].toInt(8)
            val path = match.groupValues[2]
            validateRelativePath(path)
            if ((mode and 0xE00) != 0) {
                throw IOException("Special permission bits are not allowed: $path")
            }
            if (path !in extractedFiles) {
                throw IOException("PERMISSIONS.txt references unknown file: $path")
            }
            if (modes.put(path, mode) != null) {
                throw IOException("Duplicate PERMISSIONS.txt entry: $path")
            }
        }
        if (modes.keys != extractedFiles) {
            val missing = extractedFiles - modes.keys
            throw IOException(
                "PERMISSIONS.txt is missing ${missing.size} entries: " +
                    missing.take(5).joinToString(", ")
            )
        }
        return modes
    }

    private fun parseSymlinks(text: String, extractedFiles: Set<String>): Map<String, String> {
        val links = LinkedHashMap<String, String>()
        for (raw in text.split('\n')) {
            val line = raw.trimEnd('\r')
            if (line.isEmpty()) continue
            val parts = line.split('\u2190')
            if (parts.size != 2) {
                throw IOException("Malformed SYMLINKS.txt line: $line")
            }
            val target = parts[0]
            val path = parts[1]
            validateRelativePath(path)
            if (path in extractedFiles) {
                throw IOException("Symlink path collides with regular file: $path")
            }
            if (links.containsKey(path)) {
                throw IOException("Duplicate SYMLINKS.txt entry: $path")
            }
            validateSymlinkTarget(path, target)
            links[path] = target
        }
        return links
    }

    private fun parseDirectories(
        text: String,
        extractedFiles: Set<String>,
        symlinks: Map<String, String>,
    ): Set<String> {
        val directories = LinkedHashSet<String>()
        for (raw in text.split('\n')) {
            val line = raw.trimEnd('\r')
            if (line.isEmpty()) continue
            validateRelativePath(line)
            if (line in extractedFiles) {
                throw IOException("DIRECTORIES.txt collides with regular file: $line")
            }
            if (line in symlinks) {
                throw IOException("DIRECTORIES.txt collides with symlink: $line")
            }
            if (!directories.add(line)) {
                throw IOException("Duplicate DIRECTORIES.txt entry: $line")
            }
        }
        if (directories.isEmpty()) {
            throw IOException("DIRECTORIES.txt is empty")
        }
        for (directory in directories) {
            var parent = directory.substringBeforeLast('/', "")
            while (parent.isNotEmpty()) {
                if (parent in extractedFiles) {
                    throw IOException("Directory $directory is nested under file $parent")
                }
                if (parent !in directories) {
                    throw IOException("DIRECTORIES.txt is missing parent directory: $parent")
                }
                parent = parent.substringBeforeLast('/', "")
            }
        }
        return directories
    }

    private fun applyPermissionsAndSymlinks(root: File, extracted: ExtractedArchive) {
        for (required in REQUIRED_PATHS) {
            if (required !in extracted.permissions && required !in extracted.symlinks) {
                throw IOException("Archive is missing required file: $required")
            }
        }
        for (required in REQUIRED_DIRECTORIES) {
            if (required !in extracted.directories) {
                throw IOException("Archive is missing required directory: $required")
            }
        }
        val shTarget = extracted.symlinks["bin/sh"]
            ?: throw IOException("Archive is missing required symlink: bin/sh")
        if (shTarget != "dash" && shTarget != "${Userland.PREFIX_BIN}/dash") {
            throw IOException("Unexpected bin/sh target: $shTarget")
        }

        for (directory in extracted.directories) {
            validateRelativePath(directory)
            ensureDirectories(root, directory)
        }

        for ((path, mode) in extracted.permissions) {
            val file = File(root, path)
            if (!file.isFile) {
                throw IOException("Extracted file missing: $path")
            }
            Os.chmod(file.absolutePath, mode)
        }

        for ((path, target) in extracted.symlinks) {
            val linkFile = File(root, path)
            ensureDirectories(root, path.substringBeforeLast('/', ""))
            if (Files.exists(linkFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("Symlink path already exists: $path")
            }
            Os.symlink(target, linkFile.absolutePath)
        }
    }

    private fun validateSymlinkTarget(path: String, target: String) {
        if (target.isEmpty() || target.indexOf('\n') >= 0 || target.indexOf('\u0000') >= 0 ||
            target.contains('\u2190')
        ) {
            throw IOException("Invalid symlink target for $path")
        }
        if (target.startsWith("/")) {
            if (!target.startsWith("${Userland.PREFIX}/") && !target.startsWith("/system/")) {
                throw IOException("Symlink $path points outside allowed absolute paths: $target")
            }
            return
        }
        val normalized = ArrayList<String>()
        val base = path.substringBeforeLast('/', "")
        if (base.isNotEmpty()) normalized.addAll(base.split('/'))
        for (part in target.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> {
                    if (normalized.isEmpty()) {
                        throw IOException("Symlink $path escapes the prefix: $target")
                    }
                    normalized.removeAt(normalized.size - 1)
                }
                else -> normalized.add(part)
            }
        }
    }

    private fun runSmokeTest(): String? {
        val script = listOf(
            "set -e",
            "printf 'antimatter-smoke\\n'",
            "git --version",
            "curl --version",
            "ls --version",
            "node -e 'console.log(\"node-ok\")'",
            "python3 -c 'print(\"python-ok\")'",
            "ssh -V",
            "rg --version",
            "make --version",
            "tar --version",
            "unzip -v",
            "grep --version",
            "sed --version",
            "gawk --version",
            "find --version",
            "apt --version",
            "apt-get --version",
            "dpkg --version",
            "test -d \"${Userland.PREFIX}/etc/tls/certs\"",
            "test -d \"${Userland.PREFIX}/etc/tls-3/certs\"",
            "test -f \"${Userland.PREFIX}/etc/apt/sources.list\"",
            "test -f \"${Userland.PREFIX}/var/lib/dpkg/status\"",
        ).joinToString("\n")
        return try {
            val result = CommandRunner.run(
                command = listOf(
                    "${Userland.PREFIX_BIN}/bash",
                    "--noprofile",
                    "--norc",
                    "-c",
                    script,
                ),
                environment = Userland.cleanEnvironment(),
                workingDirectory = Userland.homeDir(),
                timeoutMs = 60_000L,
            )
            when {
                result.timedOut -> "timed out"
                result.exitCode != 0 ->
                    "exit code ${result.exitCode}: ${result.output.take(500)}"
                listOf(
                    "antimatter-smoke",
                    "git version",
                    "curl ",
                    "coreutils",
                    "node-ok",
                    "python-ok",
                    "OpenSSH",
                    "ripgrep",
                    "GNU Make",
                    "GNU tar",
                    "UnZip",
                    "GNU grep",
                    "GNU sed",
                    "GNU Awk",
                    "findutils",
                    "apt ",
                    "dpkg",
                ).any { !result.output.contains(it) } ->
                    "unexpected output: ${result.output.take(500)}"
                else -> null
            }
        } catch (e: Exception) {
            "could not start bash: ${e.message}"
        }
    }

    private fun writeMarker(sha256: String) {
        val filesDir = Userland.filesDir()
        val temp = File(filesDir, ".bootstrap.sha256.tmp")
        temp.writeText("$sha256\n", StandardCharsets.UTF_8)
        Files.move(
            temp.toPath(),
            File(Userland.MARKER_PATH).toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    }

    private fun ensureRuntimeDirs() {
        ensureDirectory0700(Userland.filesDir())
        ensureDirectory0700(Userland.prefixDir())
        ensureDirectory0700(Userland.homeDir())
        ensureDirectory0700(Userland.projectsDir())
        for (relative in REQUIRED_DIRECTORIES) {
            ensureDirectory0700(File(Userland.PREFIX, relative))
        }
    }

    private fun requiredRuntimePathsPresent(): Boolean {
        for (required in REQUIRED_PATHS) {
            if (!File(Userland.PREFIX, required).exists()) return false
        }
        return true
    }

    private fun ensureDirectory0700(dir: File) {
        if (!dir.exists()) {
            if (!dir.mkdirs() && !dir.isDirectory) {
                throw IOException("Cannot create directory ${dir.absolutePath}")
            }
        }
        if (!dir.isDirectory) {
            throw IOException("Not a directory: ${dir.absolutePath}")
        }
        Os.chmod(dir.absolutePath, MODE_DIR)
    }

    private fun ensureDirectories(root: File, relativeDir: String) {
        if (relativeDir.isEmpty()) return
        var current = root
        for (part in relativeDir.split('/')) {
            current = File(current, part)
            if (!current.exists()) {
                if (!current.mkdir()) {
                    throw IOException("Cannot create directory ${current.absolutePath}")
                }
                Os.chmod(current.absolutePath, MODE_DIR)
            } else if (!current.isDirectory) {
                throw IOException("Expected directory: ${current.absolutePath}")
            }
        }
    }

    private fun validateRelativePath(path: String) {
        if (path.isEmpty() || path.startsWith("/") || path.endsWith("/")) {
            throw IOException("Unsafe archive path: $path")
        }
        if (path.indexOf('\u0000') >= 0 || path.indexOf('\n') >= 0 || path.indexOf('\r') >= 0) {
            throw IOException("Unsafe archive path: $path")
        }
        for (part in path.split('/')) {
            if (part.isEmpty() || part == "." || part == "..") {
                throw IOException("Unsafe archive path: $path")
            }
        }
    }

    private fun readLimited(input: InputStream, limit: Long): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) {
                throw IOException("Archive metadata exceeds size limit")
            }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun deleteTree(target: File) {
        val path = target.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) throw exc
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private data class ExtractedArchive(
        val files: Set<String>,
        val permissions: Map<String, Int>,
        val symlinks: Map<String, String>,
        val directories: Set<String>,
    )

    companion object {
        private const val MODE_DIR = 0x1C0 // 0700
        private const val MAX_ENTRY_BYTES = 128L * 1024 * 1024
        private const val MAX_TOTAL_BYTES = 512L * 1024 * 1024
        private const val MAX_METADATA_BYTES = 16L * 1024 * 1024
        private val METADATA_FILES = setOf("PERMISSIONS.txt", "SYMLINKS.txt", "DIRECTORIES.txt")
        private val REQUIRED_PATHS = setOf(
            "bin/bash",
            "bin/coreutils",
            "bin/curl",
            "bin/dash",
            "bin/git",
            "bin/node",
            "bin/python",
            "bin/python3",
            "bin/ssh",
            "bin/rg",
            "bin/make",
            "bin/tar",
            "bin/unzip",
            "bin/grep",
            "bin/sed",
            "bin/gawk",
            "bin/find",
            "bin/apt",
            "bin/apt-get",
            "bin/dpkg",
            "bin/dpkg-deb",
            "etc/tls/cert.pem",
            "share/LICENSES/GPL-3.0.txt",
            "etc/apt/sources.list",
            "etc/apt/trusted.gpg.d/antimatter-archive-keyring.gpg",
            "var/lib/dpkg/status",
            "var/lib/dpkg/available",
            "var/lib/dpkg/info/apt.list",
            "var/lib/dpkg/info/dpkg.list",
        )
        private val REQUIRED_DIRECTORIES = setOf(
            "etc/alternatives",
            "etc/apt",
            "etc/apt/apt.conf.d",
            "etc/apt/preferences.d",
            "etc/apt/sources.list.d",
            "etc/apt/trusted.gpg.d",
            "etc/ssh",
            "etc/tls/certs",
            "tmp",
            "var/cache/apt",
            "var/cache/apt/archives",
            "var/cache/apt/archives/partial",
            "var/empty",
            "var/lib/apt",
            "var/lib/apt/lists",
            "var/lib/apt/lists/partial",
            "var/lib/apt/mirrors",
            "var/lib/apt/mirrors/partial",
            "var/lib/apt/periodic",
            "var/lib/dpkg",
            "var/lib/dpkg/alternatives",
            "var/lib/dpkg/info",
            "var/lib/dpkg/triggers",
            "var/lib/dpkg/updates",
            "var/log",
            "var/log/apt",
            "var/run",
        )
        private val SHA256_RE = Regex("^[0-9a-f]{64}$")
        private val PERMISSIONS_LINE = Regex("^([0-7]{4}) (.+)$")
    }
}
