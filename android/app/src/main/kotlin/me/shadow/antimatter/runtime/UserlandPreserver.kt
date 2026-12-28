package me.shadow.antimatter.runtime

import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Carries packages installed after the bundled userland across an app update.
 *
 * The bundled bootstrap zip only contains the seeded 96 packages. When a new
 * bundle replaces `files/usr`, this helper looks at the old dpkg database,
 * copies the files belonging to any extra installed packages and merges their
 * dpkg status/info metadata into the freshly extracted staging prefix before
 * the atomic swap. Home and projects are never touched by the swap, and a
 * failure here aborts the upgrade before the old prefix is moved aside.
 */
object UserlandPreserver {

    data class PreservationResult(
        val preservedPackages: List<String>,
        val preservedFiles: Int,
    )

    fun preserveExtraPackages(oldPrefix: File, stagingPrefix: File): PreservationResult {
        val oldStatusFile = File(oldPrefix, "var/lib/dpkg/status")
        val newStatusFile = File(stagingPrefix, "var/lib/dpkg/status")
        if (!oldStatusFile.isFile || !newStatusFile.isFile) {
            return PreservationResult(emptyList(), 0)
        }
        val prefixPath = oldPrefix.absolutePath.trimEnd('/')
        val oldStanzas = parseStanzas(oldStatusFile.readText(StandardCharsets.UTF_8))
        val newStatusText = newStatusFile.readText(StandardCharsets.UTF_8)
        val bundledNames = parseStanzas(newStatusText)
            .mapNotNull { packageName(it) }
            .toSet()
        val preserved = oldStanzas.filter { stanza ->
            val name = packageName(stanza)
            name != null && name.isNotEmpty() && name !in bundledNames && isInstalled(stanza)
        }
        if (preserved.isEmpty()) {
            return PreservationResult(emptyList(), 0)
        }

        val infoOld = File(oldPrefix, "var/lib/dpkg/info")
        val infoNew = File(stagingPrefix, "var/lib/dpkg/info")
        if (!infoNew.exists() && !infoNew.mkdirs()) {
            throw IOException("Cannot create dpkg info directory in staging prefix")
        }

        var copiedPayloadFiles = 0
        val names = ArrayList<String>()
        for (stanza in preserved.sortedBy { packageName(it).orEmpty() }) {
            val name = packageName(stanza) ?: continue
            names.add(name)
            val listFiles = copyPackageInfo(name, infoOld, infoNew)
            for (listFile in listFiles) {
                for (rawLine in listFile.readLines(StandardCharsets.UTF_8)) {
                    val relative = relativeToPrefix(rawLine.trim(), prefixPath) ?: continue
                    if (copyPrefixEntry(oldPrefix, stagingPrefix, relative)) {
                        copiedPayloadFiles += 1
                    }
                }
            }
        }

        appendStatusStanzas(newStatusFile, newStatusText, preserved)
        copyExtendedStatesIfMissing(oldPrefix, stagingPrefix)
        return PreservationResult(names, copiedPayloadFiles)
    }

    private fun parseStanzas(text: String): List<String> {
        val normalized = text.replace("\r\n", "\n").replace('\r', '\n')
        val stanzas = ArrayList<String>()
        val current = StringBuilder()
        for (line in normalized.split('\n')) {
            if (line.isBlank()) {
                if (current.isNotEmpty()) {
                    stanzas.add(current.toString())
                    current.setLength(0)
                }
            } else {
                if (current.isNotEmpty()) current.append('\n')
                current.append(line)
            }
        }
        if (current.isNotEmpty()) stanzas.add(current.toString())
        return stanzas
    }

    private fun packageName(stanza: String): String? =
        stanza.lineSequence()
            .firstOrNull { it.startsWith("Package:") }
            ?.substringAfter("Package:")
            ?.trim()

    private fun isInstalled(stanza: String): Boolean {
        val status = stanza.lineSequence()
            .firstOrNull { it.startsWith("Status:") }
            ?.substringAfter("Status:")
            ?.trim()
            ?: return false
        val tokens = status.split(Regex("\\s+"))
        return tokens.size >= 3 && tokens[2] == "installed"
    }

    private val INFO_SUFFIXES = setOf(
        "list",
        "md5sums",
        "conffiles",
        "preinst",
        "postinst",
        "prerm",
        "postrm",
        "triggers",
        "shlibs",
        "symbols",
        "templates",
        "config",
    )

    private fun isInfoFileFor(fileName: String, packageName: String): Boolean {
        val suffix = when {
            fileName.startsWith("$packageName.") -> fileName.substring(packageName.length + 1)
            fileName.startsWith("$packageName:") ->
                fileName.substring(packageName.length + 1).substringAfter('.', "")
            else -> return false
        }
        return suffix in INFO_SUFFIXES
    }

    private fun copyPackageInfo(packageName: String, infoOld: File, infoNew: File): List<File> {
        if (!infoOld.isDirectory) return emptyList()
        val listFiles = ArrayList<File>()
        val entries = infoOld.listFiles()?.sortedBy { it.name } ?: return emptyList()
        for (source in entries) {
            if (!source.isFile || !isInfoFileFor(source.name, packageName)) continue
            val destination = File(infoNew, source.name)
            copyRegularFile(source, destination, replaceExisting = true)
            if (source.name.endsWith(".list")) listFiles.add(source)
        }
        return listFiles
    }

    private fun relativeToPrefix(entry: String, prefixPath: String): String? {
        if (entry.isEmpty()) return null
        val prefixWithSlash = "$prefixPath/"
        if (!entry.startsWith(prefixWithSlash)) return null
        val relative = entry.substring(prefixWithSlash.length).trimEnd('/')
        if (relative.isEmpty()) return null
        if (relative.startsWith("/") || relative.indexOf('\u0000') >= 0) return null
        for (part in relative.split('/')) {
            if (part.isEmpty() || part == "." || part == "..") return null
        }
        return relative
    }

    /** Returns true when a payload file or symlink was copied or created. */
    private fun copyPrefixEntry(oldPrefix: File, stagingPrefix: File, relative: String): Boolean {
        val source = File(oldPrefix, relative)
        val sourcePath = source.toPath()
        if (!Files.exists(sourcePath, LinkOption.NOFOLLOW_LINKS)) return false
        val stat = Os.lstat(source.absolutePath)
        val destination = File(stagingPrefix, relative)
        val destinationPath = destination.toPath()
        val parentRelative = relative.substringBeforeLast('/', "")
        ensureSafeDirectory(stagingPrefix, parentRelative)

        when (stat.st_mode and OsConstants.S_IFMT) {
            OsConstants.S_IFLNK -> {
                if (Files.exists(destinationPath, LinkOption.NOFOLLOW_LINKS)) return false
                val target = Os.readlink(source.absolutePath)
                Os.symlink(target, destination.absolutePath)
                return true
            }

            OsConstants.S_IFDIR -> {
                if (Files.exists(destinationPath, LinkOption.NOFOLLOW_LINKS)) {
                    return false
                }
                if (!destination.mkdir()) throw IOException("Cannot create preserved directory $relative")
                Os.chmod(destination.absolutePath, (stat.st_mode and 0x1FF).let { if (it == 0) 0x1C0 else it })
                return false
            }

            OsConstants.S_IFREG -> {
                // Never clobber files owned by the newly bundled userland.
                if (Files.exists(destinationPath, LinkOption.NOFOLLOW_LINKS)) return false
                copyRegularFile(source, destination, replaceExisting = false)
                Os.chmod(destination.absolutePath, regularMode(stat))
                return true
            }

            else -> return false
        }
    }

    private fun regularMode(stat: StructStat): Int {
        val mode = stat.st_mode and 0x1FF
        return if (mode == 0) 0x1A4 else mode // 0644 fallback
    }

    private fun copyRegularFile(source: File, destination: File, replaceExisting: Boolean) {
        val destinationPath = destination.toPath()
        if (!replaceExisting && Files.exists(destinationPath, LinkOption.NOFOLLOW_LINKS)) return
        val parent = destination.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw IOException("Cannot create directory ${parent.absolutePath}")
        }
        FileInputStream(source).use { input ->
            FileOutputStream(destination).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                }
            }
        }
    }

    private fun ensureSafeDirectory(root: File, relativeDir: String) {
        if (relativeDir.isEmpty()) return
        val rootCanonical = root.toPath().toRealPath()
        var current = root
        for (part in relativeDir.split('/')) {
            if (part.isEmpty() || part == "." || part == "..") {
                throw IOException("Unsafe preserved path component: $relativeDir")
            }
            current = File(current, part)
            val path = current.toPath()
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(path)) {
                    val resolved = path.toRealPath()
                    if (!resolved.startsWith(rootCanonical) || !Files.isDirectory(resolved)) {
                        throw IOException("Preserved path escapes staging prefix: ${current.absolutePath}")
                    }
                } else if (!Files.isDirectory(path)) {
                    throw IOException("Preserved file path traverses non-directory: ${current.absolutePath}")
                }
            } else {
                if (!current.mkdir()) throw IOException("Cannot create directory ${current.absolutePath}")
                Os.chmod(current.absolutePath, 0x1C0)
            }
        }
    }

    private fun appendStatusStanzas(statusFile: File, originalText: String, stanzas: List<String>) {
        val builder = StringBuilder(originalText.replace("\r\n", "\n").trimEnd('\n'))
        for (stanza in stanzas) {
            if (builder.isNotEmpty()) builder.append("\n\n")
            builder.append(stanza.trimEnd('\n'))
        }
        builder.append('\n')
        val temp = File(statusFile.parentFile, ".status.tmp")
        temp.writeText(builder.toString(), StandardCharsets.UTF_8)
        if (!temp.renameTo(statusFile)) {
            temp.delete()
            throw IOException("Cannot replace dpkg status file")
        }
        Os.chmod(statusFile.absolutePath, 0x1A4)
    }

    private fun copyExtendedStatesIfMissing(oldPrefix: File, stagingPrefix: File) {
        val oldStates = File(oldPrefix, "var/lib/apt/extended_states")
        val newStates = File(stagingPrefix, "var/lib/apt/extended_states")
        if (!oldStates.isFile || Files.exists(newStates.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        copyRegularFile(oldStates, newStates, replaceExisting = false)
    }
}
