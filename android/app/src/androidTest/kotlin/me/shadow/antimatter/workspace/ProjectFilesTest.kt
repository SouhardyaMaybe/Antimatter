package me.shadow.antimatter.workspace

import android.content.Context
import android.content.Intent
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class ProjectFilesTest {

    private lateinit var context: Context
    private val cleanupDirs = ArrayList<File>()

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
    }

    @After
    fun tearDown() {
        for (dir in cleanupDirs) {
            runCatching { ProjectTransfer.deleteProject(dir) }
            runCatching { dir.deleteRecursively() }
        }
    }

    private fun newProject(label: String): File {
        val project = ProjectTransfer.createProject("$label-${System.nanoTime()}")
        cleanupDirs.add(project)
        return project
    }

    @Test
    fun createRenameMoveAndDeleteEntriesStayInsideProject() {
        val project = newProject("entries")

        val file = ProjectTransfer.createEntry(project, "", "notes.txt", directory = false)
        assertEquals("notes.txt", file.name)
        assertTrue(file.isFile)
        val folder = ProjectTransfer.createEntry(project, "", "docs", directory = true)
        assertTrue(folder.isDirectory)
        val nested = ProjectTransfer.createEntry(project, "docs", "nested", directory = true)
        assertTrue(nested.isDirectory)
        assertEquals(listOf("", "docs", "docs/nested"), ProjectTransfer.listDirectories(project))

        assertThrows(IOException::class.java) {
            ProjectTransfer.createEntry(project, "", "notes.txt", directory = false)
        }
        assertThrows(IOException::class.java) {
            ProjectTransfer.createEntry(project, "", "../escape", directory = true)
        }
        assertThrows(IOException::class.java) {
            ProjectTransfer.createEntry(project, "", ".", directory = false)
        }
        assertThrows(IOException::class.java) {
            ProjectTransfer.createEntry(project, "", "a/b", directory = false)
        }
        assertThrows(IOException::class.java) {
            ProjectTransfer.resolveProjectPath(project, "../outside")
        }
        assertThrows(IOException::class.java) {
            ProjectTransfer.resolveProjectPath(project, "docs/../../outside")
        }

        val renamed = ProjectTransfer.renameEntry(project, file, "renamed.txt")
        assertEquals("renamed.txt", renamed.name)
        assertFalse(file.exists())
        ProjectTransfer.createEntry(project, "", "taken.txt", directory = false)
        assertThrows(IOException::class.java) {
            ProjectTransfer.renameEntry(project, renamed, "taken.txt")
        }

        val moved = ProjectTransfer.moveEntry(project, renamed, "docs/nested")
        assertEquals("renamed.txt", moved.name)
        assertEquals(File(nested, "renamed.txt"), moved)
        assertFalse(File(project, "renamed.txt").exists())
        assertThrows(IOException::class.java) {
            ProjectTransfer.moveEntry(project, moved, "docs/nested")
        }
        assertThrows(IOException::class.java) {
            ProjectTransfer.moveEntry(project, folder, "docs")
        }
        assertThrows(IOException::class.java) {
            ProjectTransfer.moveEntry(project, folder, "docs/nested")
        }
        assertThrows(IOException::class.java) {
            ProjectTransfer.moveEntry(project, project, "docs")
        }

        ProjectTransfer.deleteEntry(project, folder)
        assertFalse(folder.exists())
        assertThrows(IOException::class.java) {
            ProjectTransfer.deleteEntry(project, project)
        }
        assertThrows(IOException::class.java) {
            ProjectTransfer.deleteEntry(project, folder)
        }
        assertTrue(project.isDirectory)
    }

    @Test
    fun readWriteTextFilesAndRejectBinaryOrOversizedContent() {
        val project = newProject("text")
        val file = ProjectTransfer.createEntry(project, "", "hello.txt", directory = false)

        ProjectTransfer.writeTextFile(file, "line one\nünïcode\n")
        val loaded = ProjectTransfer.readTextFile(file)
        assertEquals("line one\nünïcode\n", loaded.text)
        assertFalse(loaded.truncated)

        val binary = File(project, "image.bin")
        binary.writeBytes(byteArrayOf(0x7f, 0x45, 0x4c, 0x46, 0x00, 0x01))
        assertThrows(IOException::class.java) { ProjectTransfer.readTextFile(binary) }

        val invalidUtf8 = File(project, "bad.txt")
        invalidUtf8.writeBytes(byteArrayOf(0xC3.toByte(), 0x28))
        assertThrows(IOException::class.java) { ProjectTransfer.readTextFile(invalidUtf8) }

        val huge = File(project, "huge.txt")
        huge.writeBytes(ByteArray(1_000_001) { 'a'.code.toByte() })
        assertThrows(IOException::class.java) { ProjectTransfer.readTextFile(huge) }
        assertThrows(IOException::class.java) {
            ProjectTransfer.writeTextFile(huge, "x".repeat(1_000_001))
        }

        val empty = ProjectTransfer.createEntry(project, "", "empty.txt", directory = false)
        assertEquals("", ProjectTransfer.readTextFile(empty).text)
        ProjectTransfer.writeTextFile(empty, "")
        assertEquals(0L, empty.length())
    }

    @Test
    fun renameAndDeleteProjectWithContainmentAndCollisionChecks() {
        val project = newProject("rename-project")
        File(project, "inside.txt").writeText("keep")
        val other = newProject("other-project")
        val newName = "renamed-${System.nanoTime()}"

        val renamed = ProjectTransfer.renameProject(project, newName)
        cleanupDirs.add(renamed)
        assertTrue(renamed.isDirectory)
        assertEquals(newName, renamed.name)
        assertFalse(project.exists())
        assertEquals("keep", File(renamed, "inside.txt").readText())

        assertThrows(IOException::class.java) {
            ProjectTransfer.renameProject(renamed, other.name)
        }
        assertTrue(renamed.isDirectory)
        assertThrows(IOException::class.java) {
            ProjectTransfer.renameProject(renamed, "   ")
        }

        ProjectTransfer.deleteProject(renamed)
        assertFalse(renamed.exists())
        assertThrows(IOException::class.java) {
            ProjectTransfer.deleteProject(File(context.cacheDir, "not-a-project"))
        }
        assertTrue(other.isDirectory)
    }

    @Test
    fun shareUriServesReadOnlyFileThroughProvider() {
        val project = newProject("share")
        ProjectTransfer.createEntry(project, "", "nested folder", directory = true)
        val file = ProjectTransfer.createEntry(
            project,
            "nested folder",
            "hello world.txt",
            directory = false,
        )
        ProjectTransfer.writeTextFile(file, "shared text\n")

        val uri = ProjectTransfer.shareUri(context, file)
        assertEquals("content", uri.scheme)
        assertEquals("${context.packageName}.files", uri.authority)

        val streamed = context.contentResolver.openInputStream(uri)?.use { input ->
            input.readBytes().toString(Charsets.UTF_8)
        }
        assertEquals("shared text\n", streamed)

        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(
                "hello world.txt",
                cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)),
            )
            assertEquals(
                file.length(),
                cursor.getLong(cursor.getColumnIndexOrThrow(OpenableColumns.SIZE)),
            )
        } ?: error("Provider query returned no cursor")

        assertEquals("text/plain", context.contentResolver.getType(uri))
        val descriptor: ParcelFileDescriptor? =
            context.contentResolver.openFileDescriptor(uri, "r")
        assertNotNull(descriptor)
        descriptor?.close()
        val writeAttempt = runCatching {
            context.contentResolver.openFileDescriptor(uri, "w")?.close()
        }
        assertFalse("Provider must reject write access", writeAttempt.isSuccess)

        val intent = ProjectTransfer.buildShareFileIntent(context, file)
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("text/plain", intent.type)
        assertEquals(uri, intent.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM))
        assertTrue((intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

        ProjectTransfer.deleteProject(project)
        assertThrows(IOException::class.java) {
            ProjectTransfer.shareUri(context, file)
        }
    }
}
