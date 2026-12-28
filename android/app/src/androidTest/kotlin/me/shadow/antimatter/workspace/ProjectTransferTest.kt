package me.shadow.antimatter.workspace

import android.content.Context
import android.net.Uri
import android.system.Os
import androidx.documentfile.provider.DocumentFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.shadow.antimatter.runtime.Userland
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class ProjectTransferTest {

    private lateinit var context: Context
    private lateinit var testRoot: File
    private val createdProjects = ArrayList<File>()

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        testRoot = File(
            context.cacheDir,
            "project-transfer-${System.nanoTime()}",
        ).also { assertTrue(it.mkdirs()) }
        context.getSharedPreferences("workspace_picker", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @After
    fun tearDown() {
        for (project in createdProjects) {
            project.deleteRecursively()
        }
        testRoot.deleteRecursively()
        context.getSharedPreferences("workspace_picker", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private fun tempDir(label: String): File {
        val dir = File(testRoot, "$label-${System.nanoTime()}")
        assertTrue(dir.mkdirs())
        return dir
    }

    @Test
    fun sanitizeProjectNameStripsUnsafeCharacters() {
        assertEquals("my-proj", ProjectTransfer.sanitizeProjectName("my/proj"))
        assertEquals("a-b-c", ProjectTransfer.sanitizeProjectName("a\\b/c"))
        assertEquals("name", ProjectTransfer.sanitizeProjectName("  ..name..  "))
        assertEquals("", ProjectTransfer.sanitizeProjectName("..."))
        assertEquals("", ProjectTransfer.sanitizeProjectName("   "))
        assertEquals("-bell", ProjectTransfer.sanitizeProjectName("\u0007bell"))
        assertEquals(64, ProjectTransfer.sanitizeProjectName("x".repeat(70)).length)
        assertEquals("trail", ProjectTransfer.sanitizeProjectName("trail..."))
    }

    @Test
    fun createProjectCreatesUniquePrivateDirectories() {
        val base = "phase3-test-${System.nanoTime()}"
        val first = ProjectTransfer.createProject(base)
        createdProjects.add(first)
        val second = ProjectTransfer.createProject(base)
        createdProjects.add(second)

        assertTrue(first.isDirectory)
        assertTrue(second.isDirectory)
        assertEquals(Userland.projectsDir(), first.parentFile)
        assertEquals(Userland.projectsDir(), second.parentFile)
        assertTrue(first.name.startsWith(base))
        assertTrue(second.name.startsWith(base))
        assertNotEquals(first.name, second.name)
        assertTrue(ProjectTransfer.listProjects().any { it.absolutePath == first.absolutePath })
        assertTrue(ProjectTransfer.listProjects().any { it.absolutePath == second.absolutePath })

        assertThrows(IOException::class.java) { ProjectTransfer.createProject("   ") }
        assertThrows(IOException::class.java) { ProjectTransfer.createProject("...") }
    }

    @Test
    fun importFromTreeUriCopiesNestedFoldersAndFiles() {
        val source = tempDir("import-source")
        File(source, "hello.txt").writeText("hello")
        File(source, "sub").mkdirs()
        File(source, "sub/data.txt").writeText("data")
        File(source, "empty").mkdirs()

        val first = ProjectTransfer.importFromTreeUri(context, Uri.fromFile(source))
        createdProjects.add(first.projectDir)
        assertEquals(2, first.files)
        assertEquals(2, first.directories)
        assertTrue(first.projectDir.isDirectory)
        assertEquals(source.name, first.projectDir.name)
        assertEquals("hello", File(first.projectDir, "hello.txt").readText())
        assertEquals("data", File(first.projectDir, "sub/data.txt").readText())
        assertTrue(File(first.projectDir, "empty").isDirectory)

        val second = ProjectTransfer.importFromTreeUri(context, Uri.fromFile(source))
        createdProjects.add(second.projectDir)
        assertNotEquals(first.projectDir.name, second.projectDir.name)
        assertEquals(2, second.files)
        assertEquals(2, second.directories)
    }

    @Test
    fun exportCopiesProjectAndSkipsSymlinks() {
        val project = tempDir("export-project")
        File(project, "one.txt").writeText("one")
        File(project, "nested").mkdirs()
        File(project, "nested/two.txt").writeText("two")
        File(project, "emptydir").mkdirs()
        val symlinkCreated = runCatching {
            Os.symlink(
                File(project, "one.txt").absolutePath,
                File(project, "link.txt").absolutePath,
            )
        }.isSuccess

        val targetRoot = tempDir("export-target")
        val first = ProjectTransfer.exportToTreeUri(context, Uri.fromFile(targetRoot), project)
        assertEquals(project.name, first.destinationName)
        assertEquals(2, first.files)
        assertEquals(2, first.directories)
        val destination = File(targetRoot, project.name)
        assertTrue(destination.isDirectory)
        assertEquals("one", File(destination, "one.txt").readText())
        assertEquals("two", File(destination, "nested/two.txt").readText())
        assertTrue(File(destination, "emptydir").isDirectory)
        if (symlinkCreated) {
            assertFalse(File(destination, "link.txt").exists())
        }

        val second = ProjectTransfer.exportToTreeUri(context, Uri.fromFile(targetRoot), project)
        assertEquals("${project.name}-2", second.destinationName)
        assertEquals(2, second.files)
        assertEquals(2, second.directories)
        assertTrue(File(targetRoot, "${project.name}-2").isDirectory)
        assertNull(ProjectTransfer.lastExportTreeUri(context))
        assertNull(ProjectTransfer.exportAgain(context, project))
    }

    @Test
    fun documentCopyHelpersRoundTripAndCountEntries() {
        val source = tempDir("copy-project")
        File(source, "root.txt").writeText("root")
        File(source, "Makefile").writeText("make")
        File(source, "note.unknownext").writeText("unknown")
        File(source, "dir").mkdirs()
        File(source, "dir/child.txt").writeText("child")
        File(source, "emptydir").mkdirs()

        val exportedDir = tempDir("copy-exported")
        val exported = ProjectTransfer.copyToDocument(
            context,
            source,
            DocumentFile.fromFile(exportedDir),
        )
        assertEquals(Pair(4, 2), exported)
        assertEquals("root", File(exportedDir, "root.txt").readText())
        assertEquals("make", File(exportedDir, "Makefile").readText())
        assertEquals("unknown", File(exportedDir, "note.unknownext").readText())
        assertEquals("child", File(exportedDir, "dir/child.txt").readText())
        assertTrue(File(exportedDir, "emptydir").isDirectory)

        val importedDir = tempDir("copy-imported")
        val imported = ProjectTransfer.copyFromDocument(
            context,
            DocumentFile.fromFile(source),
            importedDir,
        )
        assertEquals(Pair(4, 2), imported)
        assertEquals("root", File(importedDir, "root.txt").readText())
        assertEquals("make", File(importedDir, "Makefile").readText())
        assertEquals("unknown", File(importedDir, "note.unknownext").readText())
        assertEquals("child", File(importedDir, "dir/child.txt").readText())

        val missingProject = File(testRoot, "missing-project")
        assertThrows(IOException::class.java) {
            ProjectTransfer.exportToTreeUri(context, Uri.fromFile(exportedDir), missingProject)
        }
    }

    @Test
    fun fileSchemeExportUriIsNotRemembered() {
        val project = tempDir("unremembered-project")
        File(project, "file.txt").writeText("data")
        val targetRoot = tempDir("unremembered-target")
        val uri = Uri.fromFile(targetRoot)
        context.getSharedPreferences("workspace_picker", Context.MODE_PRIVATE)
            .edit()
            .putString("last_export_tree_uri", uri.toString())
            .commit()
        assertNull(ProjectTransfer.lastExportTreeUri(context))
    }
}
