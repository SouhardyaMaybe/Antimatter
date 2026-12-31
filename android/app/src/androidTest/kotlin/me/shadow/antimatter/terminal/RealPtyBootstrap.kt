package me.shadow.antimatter.terminal

import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import java.io.BufferedInputStream
import java.io.File
import java.util.zip.ZipInputStream

/**
 * Stages the minimal x86_64 test-only userland under the exact production
 * prefix so instrumented tests can spawn the real Rust PTY and real bash.
 *
 * The archive is an androidTest asset built only by CI. Production APKs ship
 * the arm64 bootstrap asset and never include this test archive.
 */
object RealPtyBootstrap {
    const val FILES_ROOT = "/data/data/me.shadow.antimatter/files"
    const val PREFIX = "$FILES_ROOT/usr"
    const val HOME = "$FILES_ROOT/home"
    const val PROJECTS = "$FILES_ROOT/projects"
    const val TMPDIR = "$PREFIX/tmp"
    const val ASSET = "bootstrap-test-x86_64.zip"

    private val metadataFiles = setOf("PERMISSIONS.txt", "SYMLINKS.txt", "DIRECTORIES.txt")

    @Volatile
    private var installed = false

    fun ensureInstalled() {
        if (installed && File("$PREFIX/bin/bash").canExecute()) return
        synchronized(this) {
            if (installed && File("$PREFIX/bin/bash").canExecute()) return
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val targetContext = instrumentation.targetContext
            val expected = File(FILES_ROOT).canonicalFile
            val actual = File(targetContext.filesDir.absolutePath).canonicalFile
            check(actual == expected) {
                "Target filesDir ${actual.path} does not match production root ${expected.path}"
            }

            val staging = File("$FILES_ROOT/usr.test-staging")
            staging.deleteRecursively()
            check(staging.mkdirs()) { "Cannot create staging directory ${staging.path}" }

            var fileCount = 0
            var entryCount = 0
            instrumentation.context.assets.open(ASSET).use { raw ->
                ZipInputStream(BufferedInputStream(raw)).use { zip ->
                    while (true) {
                        val entry = zip.nextEntry ?: break
                        entryCount += 1
                        require(!entry.isDirectory) { "Unexpected directory entry ${entry.name}" }
                        val name = entry.name
                        require(safeRelative(name)) { "Unsafe archive entry $name" }
                        require(!name.startsWith("usr/")) { "Archive entry must be prefix-relative: $name" }
                        if (name in metadataFiles) {
                            continue
                        }
                        val destination = File(staging, name)
                        destination.parentFile?.let { parent ->
                            check(parent.exists() || parent.mkdirs()) {
                                "Cannot create parent ${parent.path}"
                            }
                        }
                        destination.outputStream().use { output -> zip.copyTo(output, 64 * 1024) }
                        fileCount += 1
                    }
                }
            }
            check(entryCount > 0 && fileCount > 0) { "Test bootstrap archive is empty" }

            fun metadata(name: String): List<String> {
                val file = File(staging, name)
                check(file.isFile) { "Test bootstrap is missing $name" }
                return file.readLines(Charsets.UTF_8).filter { it.isNotEmpty() }
            }

            val directories = metadata("DIRECTORIES.txt")
            val permissions = metadata("PERMISSIONS.txt")
            val symlinks = metadata("SYMLINKS.txt")
            for (name in metadataFiles) {
                File(staging, name).delete()
            }

            for (relative in directories) {
                require(safeRelative(relative)) { "Unsafe directory $relative" }
                val dir = File(staging, relative)
                check(dir.isDirectory || dir.mkdirs()) { "Cannot create directory $relative" }
            }
            for (line in permissions) {
                val space = line.indexOf(' ')
                require(space > 0) { "Malformed PERMISSIONS.txt line: $line" }
                val mode = line.substring(0, space).toInt(8)
                val relative = line.substring(space + 1)
                require(safeRelative(relative)) { "Unsafe permissions path $relative" }
                val file = File(staging, relative)
                check(file.isFile) { "Permissions entry is missing: $relative" }
                Os.chmod(file.path, mode and 0x1FF)
            }
            for (line in symlinks) {
                val separator = line.indexOf('\u2190')
                require(separator > 0) { "Malformed SYMLINKS.txt line: $line" }
                val target = line.substring(0, separator)
                val relative = line.substring(separator + 1)
                require(target.isNotEmpty() && safeRelative(relative)) {
                    "Unsafe symlink entry: $line"
                }
                val link = File(staging, relative)
                link.parentFile?.let { parent ->
                    check(parent.exists() || parent.mkdirs()) { "Cannot create parent of $relative" }
                }
                if (link.exists()) link.delete()
                Os.symlink(target, link.path)
            }

            val prefix = File(PREFIX)
            if (prefix.exists()) {
                check(prefix.deleteRecursively()) { "Cannot reset ${prefix.path}" }
            }
            check(staging.renameTo(prefix)) { "Cannot install test prefix" }
            Os.chmod(PREFIX, 0x1C0) // 0700
            for (relative in directories) {
                runCatching { Os.chmod(File(prefix, relative).path, 0x1C0) }
            }
            for (dir in listOf(HOME, PROJECTS, TMPDIR)) {
                val file = File(dir)
                if (!file.exists()) {
                    check(file.mkdirs()) { "Cannot create $dir" }
                }
                Os.chmod(dir, 0x1C0)
            }
            check(File("$PREFIX/bin/bash").canExecute()) {
                "Staged bash is not executable"
            }
            installed = true
        }
    }

    private fun safeRelative(name: String): Boolean {
        if (name.isEmpty() || name.startsWith("/") || name.contains('\u0000')) return false
        val parts = name.split('/')
        return parts.none { it.isEmpty() || it == "." || it == ".." }
    }
}
