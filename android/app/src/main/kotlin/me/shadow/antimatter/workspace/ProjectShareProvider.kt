package me.shadow.antimatter.workspace

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Read-only content provider exposing files inside app-private projects to
 * apps chosen through the system share sheet. Grants are per-URI and read-only.
 */
class ProjectShareProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? {
        val file = resolve(uri) ?: return null
        return ProjectTransfer.mimeTypeForName(file.name)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Project files are shared read-only")
        val file = resolve(uri) ?: throw FileNotFoundException("No shared file for $uri")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val file = resolve(uri) ?: return null
        val columns = projection?.takeIf { it.isNotEmpty() }
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(columns)
        val row = ArrayList<Any?>(columns.size)
        for (column in columns) {
            row.add(
                when (column) {
                    OpenableColumns.DISPLAY_NAME -> file.name
                    OpenableColumns.SIZE -> file.length()
                    else -> null
                },
            )
        }
        cursor.addRow(row.toTypedArray())
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("Read-only provider")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Read-only provider")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = throw UnsupportedOperationException("Read-only provider")

    private fun resolve(uri: Uri): File? {
        val ctx: Context = context ?: return null
        if (uri.authority != "${ctx.packageName}.files") return null
        val segments = uri.pathSegments
        if (segments.isEmpty()) return null
        val root = runCatching {
            ProjectTransfer.ensureProjectsDir().canonicalFile
        }.getOrNull() ?: return null
        var current = root
        for (segment in segments) {
            if (segment.isEmpty() || segment == "." || segment == ".." ||
                segment.contains('/') || segment.contains('\\') || segment.contains('\u0000')
            ) {
                return null
            }
            current = File(current, segment)
        }
        val canonical = runCatching { current.canonicalFile }.getOrNull() ?: return null
        if (!canonical.path.startsWith(root.path + File.separator)) return null
        if (!canonical.isFile) return null
        return canonical
    }
}
