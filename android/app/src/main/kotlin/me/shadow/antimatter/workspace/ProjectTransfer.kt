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

    fun mimeTypeForName(name: String): String = mimeTypeFor(name)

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
    // ---------------------------------------------------------------------
    // In-project file operations used by the file explorer and text editor.
    // Every path is canonicalised and verified to stay inside the project.
    // ---------------------------------------------------------------------

    private fun canonicalProject(project: File): File {
        val root = canonicalProjectsRoot()
        val canonical = try {
            project.canonicalFile
        } catch (error: IOException) {
            throw IOException("Cannot resolve project folder", error)
        }
        if (canonical == root || !canonical.path.startsWith(root.path + File.separator)) {
            throw IOException("Project folder is outside app storage")
        }
        if (!canonical.isDirectory) throw IOException("Project folder is missing")
        return canonical
    }

    private fun canonicalProjectsRoot(): File {
        val root = try {
            ensureProjectsDir().canonicalFile
        } catch (error: IOException) {
            throw IOException("Cannot resolve projects folder", error)
        }
        return root
    }

    private fun ensureInside(root: File, candidate: File): File {
        val canonical = try {
            candidate.canonicalFile
        } catch (error: IOException) {
            throw IOException("Cannot resolve path", error)
        }
        if (canonical != root && !canonical.path.startsWith(root.path + File.separator)) {
            throw IOException("Path is outside the project")
        }
        return canonical
    }

    fun validateEntryName(raw: String): String {
        val name = raw.trim()
        if (name.isEmpty()) throw IOException("Name cannot be empty")
        if (name == "." || name == "..") throw IOException("Invalid name")
        if (name.length > 128) throw IOException("Name is too long")
        if (name.any { it == '/' || it == '\\' || it == '\u0000' || it.isISOControl() }) {
            throw IOException("Name contains invalid characters")
        }
        return name
    }

    /** Resolves a slash-separated relative path inside [project]; empty is the project root. */
    fun resolveProjectPath(project: File, relativePath: String): File {
        val root = canonicalProject(project)
        if (relativePath.isEmpty()) return root
        var current = root
        for (part in relativePath.split('/')) {
            if (part.isEmpty() || part == "." || part == ".." ||
                part.contains('\\') || part.contains('\u0000')
            ) {
                throw IOException("Invalid path")
            }
            current = File(current, part)
        }
        return ensureInside(root, current)
    }

    fun relativePathOf(project: File, file: File): String {
        val root = canonicalProject(project)
        val canonical = ensureInside(root, file)
        if (canonical == root) return ""
        val relative = root.toPath().relativize(canonical.toPath()).toString()
        return relative.replace(File.separatorChar, '/')
    }

    fun listChildren(project: File, relativeDir: String): List<File> {
        val dir = resolveProjectPath(project, relativeDir)
        if (!dir.isDirectory) throw IOException("Folder is missing")
        val children: List<File> = dir.listFiles()?.toList() ?: emptyList()
        return children
            .filterNot { Files.isSymbolicLink(it.toPath()) }
            .sortedWith(
                compareByDescending<File> { it.isDirectory }
                    .thenBy { it.name.lowercase() }
                    .thenBy { it.name },
            )
    }

    /** Relative paths of every directory inside [project], including "" for the root. */
    fun listDirectories(project: File): List<String> {
        val root = canonicalProject(project)
        val result = ArrayList<String>()
        fun visit(dir: File, relative: String) {
            result.add(relative)
            val children = dir.listFiles() ?: return
            for (child in children) {
                if (Files.isSymbolicLink(child.toPath())) continue
                if (!child.isDirectory) continue
                val childRelative = if (relative.isEmpty()) child.name else "$relative/${child.name}"
                visit(child, childRelative)
            }
        }
        visit(root, "")
        return result.sorted()
    }

    fun projectDisplayPath(project: File, file: File): String {
        val relative = relativePathOf(project, file)
        return if (relative.isEmpty()) project.name else "${project.name}/$relative"
    }

    fun createEntry(project: File, relativeDir: String, rawName: String, directory: Boolean): File {
        val root = canonicalProject(project)
        val dir = resolveProjectPath(project, relativeDir)
        if (!dir.isDirectory) throw IOException("Folder is missing")
        val name = validateEntryName(rawName)
        val destination = ensureInside(root, File(dir, name))
        if (destination.parentFile != dir) throw IOException("Invalid name")
        if (Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("A file or folder named \"$name\" already exists")
        }
        if (directory) {
            if (!destination.mkdir()) throw IOException("Cannot create folder $name")
        } else {
            val created = try {
                destination.createNewFile()
            } catch (error: IOException) {
                throw IOException("Cannot create file $name", error)
            }
            if (!created) throw IOException("A file or folder named \"$name\" already exists")
        }
        return destination
    }

    fun renameEntry(project: File, file: File, rawNewName: String): File {
        val root = canonicalProject(project)
        val source = ensureInside(root, file)
        if (source == root) throw IOException("Cannot rename the project folder here")
        if (Files.isSymbolicLink(file.toPath())) throw IOException("Cannot modify symbolic links")
        if (!source.exists()) throw IOException("File or folder is missing")
        val name = validateEntryName(rawNewName)
        val destination = ensureInside(root, File(source.parentFile, name))
        if (destination.parentFile != source.parentFile) throw IOException("Invalid name")
        if (destination == source) return source
        if (Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("A file or folder named \"$name\" already exists")
        }
        try {
            Files.move(source.toPath(), destination.toPath())
        } catch (error: IOException) {
            throw IOException("Cannot rename to $name", error)
        }
        return destination
    }

    fun moveEntry(project: File, file: File, targetRelativeDir: String): File {
        val root = canonicalProject(project)
        val source = ensureInside(root, file)
        if (source == root) throw IOException("Cannot move the project folder here")
        if (Files.isSymbolicLink(file.toPath())) throw IOException("Cannot modify symbolic links")
        if (!source.exists()) throw IOException("File or folder is missing")
        val targetDir = resolveProjectPath(project, targetRelativeDir)
        if (!targetDir.isDirectory) throw IOException("Destination folder is missing")
        if (targetDir == source.parentFile) throw IOException("Already in that folder")
        if (source.isDirectory &&
            (targetDir == source || targetDir.path.startsWith(source.path + File.separator))
        ) {
            throw IOException("Cannot move a folder inside itself")
        }
        val destination = ensureInside(root, File(targetDir, source.name))
        if (destination.parentFile != targetDir) throw IOException("Invalid destination")
        if (Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("A file or folder named \"${source.name}\" already exists there")
        }
        try {
            Files.move(source.toPath(), destination.toPath())
        } catch (error: IOException) {
            throw IOException("Cannot move ${source.name}", error)
        }
        return destination
    }

    fun deleteEntry(project: File, file: File) {
        val root = canonicalProject(project)
        val target = ensureInside(root, file)
        if (target == root) throw IOException("Cannot delete the project folder here")
        if (Files.isSymbolicLink(file.toPath())) {
            if (!Files.deleteIfExists(file.toPath())) throw IOException("Entry is missing")
            return
        }
        if (!target.exists()) throw IOException("Entry is missing")
        if (!target.deleteRecursively()) {
            if (target.exists()) throw IOException("Cannot delete ${target.name}")
        }
    }

    fun renameProject(project: File, rawNewName: String): File {
        val root = canonicalProjectsRoot()
        val source = canonicalProject(project)
        if (source.parentFile != root) throw IOException("Project folder is outside app storage")
        val name = sanitizeProjectName(rawNewName)
        if (name.isEmpty()) throw IOException("Project name is empty or invalid")
        val destination = ensureInside(root, File(root, name))
        if (destination == source) return source
        if (Files.exists(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw IOException("A project named \"$name\" already exists")
        }
        try {
            Files.move(source.toPath(), destination.toPath())
        } catch (error: IOException) {
            throw IOException("Cannot rename project to $name", error)
        }
        return destination
    }

    fun deleteProject(project: File) {
        val root = canonicalProjectsRoot()
        val target = canonicalProject(project)
        if (target.parentFile != root) throw IOException("Project folder is outside app storage")
        if (!target.deleteRecursively() && target.exists()) {
            throw IOException("Cannot delete project ${target.name}")
        }
    }

    private const val MAX_EDITABLE_FILE_BYTES = 1_000_000

    data class TextFileContent(
        val text: String,
        val truncated: Boolean,
    )

    fun readTextFile(file: File): TextFileContent {
        if (!file.isFile) throw IOException("File is missing")
        if (file.length() > MAX_EDITABLE_FILE_BYTES) {
            throw IOException("File is too large to edit (${file.length()} bytes)")
        }
        val bytes = try {
            file.readBytes()
        } catch (error: IOException) {
            throw IOException("Cannot read ${file.name}", error)
        }
        if (bytes.any { it == 0.toByte() }) {
            throw IOException("${file.name} is not a text file")
        }
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        val text = try {
            decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw IOException("${file.name} is not a UTF-8 text file")
        }
        return TextFileContent(text = text, truncated = false)
    }

    fun writeTextFile(file: File, content: String) {
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_EDITABLE_FILE_BYTES) {
            throw IOException("File is too large to save")
        }
        if (file.parentFile?.let { !it.isDirectory } != false) {
            throw IOException("Folder is missing")
        }
        val temp = File(file.parentFile, ".${file.name}.saving")
        try {
            FileOutputStream(temp, false).use { out ->
                out.write(bytes)
                out.flush()
            }
            try {
                Files.move(
                    temp.toPath(),
                    file.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (error: IOException) {
                if (!temp.renameTo(file)) throw error
            }
        } catch (error: IOException) {
            runCatching { temp.delete() }
            throw IOException("Cannot save ${file.name}", error)
        } finally {
            runCatching { if (temp.exists()) temp.delete() }
        }
    }

    /** Content URI served read-only by ProjectShareProvider for a file inside a project. */
    fun shareUri(context: Context, file: File): Uri {
        val root = canonicalProjectsRoot()
        val canonical = ensureInside(root, file)
        if (canonical == root) throw IOException("Cannot share the projects folder")
        if (!canonical.isFile) throw IOException("Only files can be shared")
        val relative = root.toPath().relativize(canonical.toPath())
        val builder = Uri.Builder()
            .scheme("content")
            .authority("${context.applicationContext.packageName}.files")
        for (part in relative) {
            builder.appendPath(part.toString())
        }
        return builder.build()
    }

    fun buildShareFileIntent(context: Context, file: File): Intent {
        val uri = shareUri(context, file)
        return Intent(Intent.ACTION_SEND).apply {
            type = mimeTypeForName(file.name)
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun shareFile(context: Context, file: File): Boolean = runCatching {
        val chooser = Intent.createChooser(buildShareFileIntent(context, file), "Share file")
        if (context !is android.app.Activity) {
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }.isSuccess
}
