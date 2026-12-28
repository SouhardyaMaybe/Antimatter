package me.shadow.antimatter.workspace

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import me.shadow.antimatter.runtime.Userland
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * Project directories live in app-private storage under `files/projects`.
 * SAF folder pickers are used to copy projects in and out; tree URI access is
 * persisted so the last export folder can be reused without re-picking.
 */
object ProjectTransfer {
    data class ImportResult(
        val projectDir: File,
        val files: Int,
        val directories: Int,
    )

    data class ExportResult(
        val destinationName: String,
        val files: Int,
        val directories: Int,
    )

    private data class Stats(val files: Int = 0, val directories: Int = 0) {
        operator fun plus(other: Stats) = Stats(files + other.files, directories + other.directories)
    }

    private const val PREFS = "workspace_picker"
    private const val PREF_LAST_EXPORT_URI = "last_export_tree_uri"

    fun listProjects(): List<File> {
        val root = ensureProjectsDir()
        return root.listFiles()
            ?.filter { it.isDirectory }
            ?.sortedBy { it.name.lowercase() }
            ?: emptyList()
    }

    fun ensureProjectsDir(): File {
        val dir = Userland.projectsDir()
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("Cannot create projects directory")
        }
        return dir
    }

    fun createProject(rawName: String): File {
        val name = sanitizeProjectName(rawName)
        if (name.isEmpty()) throw IOException("Project name is empty or invalid")
        return uniqueLocalDirectory(ensureProjectsDir(), name)
    }

    fun importFromTreeUri(context: Context, treeUri: Uri): ImportResult {
        // The source is copied into app storage immediately, so the picker's
        // one-shot read grant is enough and no long-lived permission is kept.
        val tree = openTreeDocument(context, treeUri)
            ?: throw IOException("Cannot open selected folder")
        val root = ensureProjectsDir()
        val base = sanitizeProjectName(tree.name ?: "imported-project").ifEmpty { "imported-project" }
        val destination = uniqueLocalDirectory(root, base)
        return try {
            val (files, directories) = copyFromDocument(context, tree, destination)
            ImportResult(destination, files, directories)
        } catch (error: Throwable) {
            runCatching { destination.deleteRecursively() }
            throw error
        }
    }

    fun exportToTreeUri(context: Context, treeUri: Uri, projectDir: File): ExportResult {
        val persisted = persistTreeAccess(context, treeUri, write = true)
        val export = exportWithTreeUri(context, treeUri, projectDir)
        if (persisted) {
            prefs(context).edit().putString(PREF_LAST_EXPORT_URI, treeUri.toString()).apply()
        }
        return export
    }

    fun exportAgain(context: Context, projectDir: File): ExportResult? {
        val uri = lastExportTreeUri(context) ?: return null
        return exportWithTreeUri(context, uri, projectDir)
    }

    fun lastExportTreeUri(context: Context): Uri? {
        val raw = prefs(context).getString(PREF_LAST_EXPORT_URI, null) ?: return null
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return null
        val permission = context.contentResolver.persistedUriPermissions
            .any { it.uri == uri && it.isWritePermission }
        if (!permission) {
            prefs(context).edit().remove(PREF_LAST_EXPORT_URI).apply()
            return null
        }
        return uri
    }

    private fun exportWithTreeUri(context: Context, treeUri: Uri, projectDir: File): ExportResult {
        if (!projectDir.isDirectory) throw IOException("Project folder is missing")
        val tree = openTreeDocument(context, treeUri)
            ?: throw IOException("Cannot open export folder")
        val base = sanitizeProjectName(projectDir.name).ifEmpty { "project" }
        val destination = createUniqueDocumentDirectory(tree, base)
        return try {
            val (files, directories) = copyToDocument(context, projectDir, destination)
            ExportResult(destination.name ?: base, files, directories)
        } catch (error: Throwable) {
            runCatching { destination.delete() }
            throw error
        }
    }

    private fun openTreeDocument(context: Context, treeUri: Uri): DocumentFile? {
        if (treeUri.scheme == "file") {
            val path = treeUri.path ?: return null
            val directory = File(path)
            return if (directory.isDirectory) DocumentFile.fromFile(directory) else null
        }
        return try {
            DocumentFile.fromTreeUri(context, treeUri)
        } catch (_: Exception) {
            null
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun persistTreeAccess(context: Context, uri: Uri, write: Boolean): Boolean {
        if (uri.scheme != "content") return false
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val writeFlag = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val flags = if (write) read or writeFlag else read
        return try {
            context.contentResolver.takePersistableUriPermission(uri, flags)
            true
        } catch (_: SecurityException) {
            // The provider may not offer persistable access; the current
            // one-shot grant still works for this copy.
            false
        }
    }

    private fun uniqueLocalDirectory(parent: File, base: String): File {
        var index = 1
        while (true) {
            val name = if (index == 1) base else "$base-$index"
            val candidate = File(parent, name)
            if (!Files.exists(candidate.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                if (candidate.mkdir()) return candidate
                throw IOException("Cannot create project folder $name")
            }
            index += 1
        }
    }

    private fun createUniqueDocumentDirectory(parent: DocumentFile, base: String): DocumentFile {
        var index = 1
        while (true) {
            val name = if (index == 1) base else "$base-$index"
            if (parent.findFile(name) == null) {
                val created = parent.createDirectory(name)
                if (created != null) return created
            }
            index += 1
            if (index > 1000) throw IOException("Cannot create export folder $base")
        }
    }

    fun copyFromDocument(context: Context, source: DocumentFile, destination: File): Pair<Int, Int> {
        val stats = copyDocumentChildren(context, source, destination)
        return Pair(stats.files, stats.directories)
    }

    private fun copyDocumentChildren(
        context: Context,
        source: DocumentFile,
        destination: File,
    ): Stats {
        var stats = Stats()
        val children = source.listFiles()?.sortedBy { it.name.orEmpty() } ?: emptyList()
        for (child in children) {
            val name = safeChildName(child.name) ?: continue
            if (isLocalSymlink(child)) continue
            if (child.isDirectory) {
                val dir = File(destination, name)
                if (!dir.exists() && !dir.mkdir()) {
                    throw IOException("Cannot create directory $name")
                }
                stats = stats + Stats(directories = 1) + copyDocumentChildren(context, child, dir)
            } else if (child.isFile) {
                val output = File(destination, name)
                openDocumentInput(context, child).use { input ->
                    FileOutputStream(output).use { out -> input.copyTo(out, 64 * 1024) }
                }
                stats = stats + Stats(files = 1)
            }
        }
        return stats
    }

    private fun isLocalSymlink(document: DocumentFile): Boolean {
        val uri = document.uri
        if (uri.scheme != "file") return false
        val path = uri.path ?: return false
        return Files.isSymbolicLink(File(path).toPath())
    }

    fun copyToDocument(context: Context, sourceDir: File, destination: DocumentFile): Pair<Int, Int> {
        val stats = copyLocalChildren(context, sourceDir, destination)
        return Pair(stats.files, stats.directories)
    }

    private fun copyLocalChildren(
        context: Context,
        sourceDir: File,
        destination: DocumentFile,
    ): Stats {
        var stats = Stats()
        val children = sourceDir.listFiles()?.sortedBy { it.name } ?: emptyList()
        for (child in children) {
            if (Files.isSymbolicLink(child.toPath())) {
                // SAF has no symlink concept; skip links to avoid loops or escaping the project.
                continue
            }
            val name = safeChildName(child.name) ?: continue
            if (child.isDirectory) {
                val dir = destination.createDirectory(name)
                    ?: throw IOException("Cannot create folder $name")
                stats = stats + Stats(directories = 1) + copyLocalChildren(context, child, dir)
            } else if (child.isFile) {
                val file = destination.createFile(mimeTypeFor(name), name)
                    ?: throw IOException("Cannot create file $name")
                if (file.name != name && (!file.renameTo(name) || file.name != name)) {
                    throw IOException("Cannot name exported file $name")
                }
                openDocumentOutput(context, file).use { out ->
                    FileInputStream(child).use { input -> input.copyTo(out, 64 * 1024) }
                }
                stats = stats + Stats(files = 1)
            }
        }
        return stats
    }

    private fun openDocumentInput(context: Context, document: DocumentFile): InputStream {
        val uri = document.uri
        if (uri.scheme == "file") {
            val path = uri.path ?: throw IOException("Invalid local document URI")
            return FileInputStream(File(path))
        }
        return context.contentResolver.openInputStream(uri)
            ?: throw IOException("Cannot read ${document.name ?: "file"}")
    }

    private fun openDocumentOutput(context: Context, document: DocumentFile): OutputStream {
        val uri = document.uri
        if (uri.scheme == "file") {
            val path = uri.path ?: throw IOException("Invalid local document URI")
            return FileOutputStream(File(path), false)
        }
        return context.contentResolver.openOutputStream(uri, "w")
            ?: throw IOException("Cannot write ${document.name ?: "file"}")
    }

    fun sanitizeProjectName(raw: String): String {
        val builder = StringBuilder()
        for (ch in raw.trim()) {
            builder.append(
                if (ch == '/' || ch == '\\' || ch == '\u0000' || ch.isISOControl()) '-' else ch
            )
        }
        return builder.toString().trim('.', ' ').take(64).trimEnd('.', ' ')
    }

    private fun mimeTypeFor(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return "application/octet-stream"
        val extension = name.substring(dot + 1).lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?: "application/octet-stream"
    }

    private fun safeChildName(raw: String?): String? {
        if (raw.isNullOrEmpty() || raw == "." || raw == "..") return null
        if (raw.indexOf('/') >= 0 || raw.indexOf('\\') >= 0 || raw.indexOf('\u0000') >= 0) return null
        return raw
    }
}
