package me.shadow.antimatter.runtime

import android.content.Context
import android.system.Os
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class UserlandPreserverTest {

    private lateinit var context: Context
    private lateinit var testRoot: File

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        testRoot = File(
            context.cacheDir,
            "userland-preserver-${System.nanoTime()}",
        ).also { assertTrue(it.mkdirs()) }
    }

    @After
    fun tearDown() {
        testRoot.deleteRecursively()
    }

    private fun writeFile(file: File, content: String, mode: Int = 0x1A4) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            assertTrue(parent.mkdirs())
        }
        file.writeText(content)
        Os.chmod(file.absolutePath, mode)
    }

    private fun statusPackages(text: String): List<String> =
        text.lineSequence()
            .filter { it.startsWith("Package:") }
            .map { it.substringAfter("Package:").trim() }
            .toList()

    private fun createStaging(newPrefix: File, status: String): File {
        val statusFile = File(newPrefix, "var/lib/dpkg/status")
        writeFile(statusFile, status)
        assertTrue(File(newPrefix, "var/lib/dpkg/info").mkdirs())
        writeFile(File(newPrefix, "bin/bash"), "bundled-bash", 0x1ED)
        assertTrue(File(newPrefix, "lib").mkdirs())
        return statusFile
    }

    @Test
    fun preservesInstalledExtraPackagesWithoutClobberingBundledFiles() {
        val oldPrefix = File(testRoot, "old")
        val newPrefix = File(testRoot, "new")

        val bundledStatus = """
            Package: bash
            Status: install ok installed
            Version: 5.2
            Architecture: aarch64
        """.trimIndent() + "\n"
        val newStatusFile = createStaging(newPrefix, bundledStatus)

        val oldStatus = """
            Package: bash
            Status: install ok installed
            Version: 5.2
            Architecture: aarch64

            Package: extra
            Status: install ok installed
            Version: 1.2.3
            Architecture: aarch64
            Description: extra
             preserved package

            Package: removed
            Status: deinstall ok config-files
            Version: 0.1

            Package: unpacked
            Status: install ok unpacked
            Version: 0.2
        """.trimIndent() + "\n"
        writeFile(File(oldPrefix, "var/lib/dpkg/status"), oldStatus)
        writeFile(File(oldPrefix, "bin/extra-tool"), "extra-tool", 0x1E8)
        writeFile(File(oldPrefix, "bin/bash"), "old-bash", 0x1ED)
        writeFile(File(oldPrefix, "lib/extra/data.txt"), "extra-data", 0x1A0)
        val extraList = listOf(
            "${oldPrefix.absolutePath}/bin/extra-tool",
            "${oldPrefix.absolutePath}/lib/extra",
            "${oldPrefix.absolutePath}/lib/extra/data.txt",
            "${oldPrefix.absolutePath}/bin/extra-link",
            "${oldPrefix.absolutePath}/bin/bash",
            "${oldPrefix.absolutePath}/../outside.txt",
            "/system/bin/outside",
        ).joinToString("\n") + "\n"
        writeFile(File(oldPrefix, "var/lib/dpkg/info/extra.list"), extraList)
        writeFile(File(oldPrefix, "var/lib/dpkg/info/extra.md5sums"), "checksum\n")
        writeFile(File(oldPrefix, "var/lib/dpkg/info/extra.conffiles"), "/etc/extra.conf\n")
        writeFile(File(oldPrefix, "var/lib/dpkg/info/extra-other.list"), "unrelated\n")
        writeFile(File(oldPrefix, "var/lib/dpkg/info/extra.foo.list"), "other-package\n")
        writeFile(File(oldPrefix, "var/lib/dpkg/info/removed.list"), "removed\n")
        val extendedStates = "Package: extra\nArchitecture: aarch64\nAuto-Installed: 1\n"
        writeFile(File(oldPrefix, "var/lib/apt/extended_states"), extendedStates)
        val symlinkCreated = runCatching {
            Os.symlink("extra-tool", File(oldPrefix, "bin/extra-link").absolutePath)
        }.isSuccess

        val result = UserlandPreserver.preserveExtraPackages(oldPrefix, newPrefix)

        assertEquals(listOf("extra"), result.preservedPackages)
        assertEquals(if (symlinkCreated) 3 else 2, result.preservedFiles)

        val copiedTool = File(newPrefix, "bin/extra-tool")
        assertTrue(copiedTool.isFile)
        assertEquals("extra-tool", copiedTool.readText())
        assertEquals(0x1E8, Os.stat(copiedTool.absolutePath).st_mode and 0x1FF)
        val copiedData = File(newPrefix, "lib/extra/data.txt")
        assertTrue(copiedData.isFile)
        assertEquals("extra-data", copiedData.readText())
        assertEquals(0x1A0, Os.stat(copiedData.absolutePath).st_mode and 0x1FF)
        assertTrue(Files.isDirectory(File(newPrefix, "lib/extra").toPath()))
        assertEquals("bundled-bash", File(newPrefix, "bin/bash").readText())
        assertFalse(File(testRoot, "outside.txt").exists())
        if (symlinkCreated) {
            val copiedLink = File(newPrefix, "bin/extra-link").toPath()
            assertTrue(Files.isSymbolicLink(copiedLink))
            assertEquals("extra-tool", Os.readlink(copiedLink.toString()))
        }

        val newInfo = File(newPrefix, "var/lib/dpkg/info")
        assertEquals(extraList, File(newInfo, "extra.list").readText())
        assertEquals("checksum\n", File(newInfo, "extra.md5sums").readText())
        assertEquals("/etc/extra.conf\n", File(newInfo, "extra.conffiles").readText())
        assertFalse(File(newInfo, "extra-other.list").exists())
        assertFalse(File(newInfo, "extra.foo.list").exists())
        assertFalse(File(newInfo, "removed.list").exists())

        val statusText = newStatusFile.readText()
        assertEquals(listOf("bash", "extra"), statusPackages(statusText))
        assertTrue(statusText.contains("Description: extra\n preserved package"))
        assertEquals(0x1A4, Os.stat(newStatusFile.absolutePath).st_mode and 0x1FF)
        assertEquals(
            extendedStates,
            File(newPrefix, "var/lib/apt/extended_states").readText(),
        )
    }

    @Test
    fun missingOrBundleOnlyDatabasesAreNoOps() {
        val missing = UserlandPreserver.preserveExtraPackages(
            File(testRoot, "missing-old"),
            File(testRoot, "missing-new"),
        )
        assertTrue(missing.preservedPackages.isEmpty())
        assertEquals(0, missing.preservedFiles)

        val oldPrefix = File(testRoot, "bundle-old")
        val newPrefix = File(testRoot, "bundle-new")
        val status = """
            Package: bash
            Status: install ok installed
            Version: 5.2
        """.trimIndent() + "\n"
        val newStatusFile = createStaging(newPrefix, status)
        writeFile(File(oldPrefix, "var/lib/dpkg/status"), status)
        val result = UserlandPreserver.preserveExtraPackages(oldPrefix, newPrefix)
        assertTrue(result.preservedPackages.isEmpty())
        assertEquals(0, result.preservedFiles)
        assertEquals(status, newStatusFile.readText())
    }
}
