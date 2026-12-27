package me.shadow.antimatter

import androidx.test.ext.junit.runners.AndroidJUnit4
import me.shadow.antimatter.runtime.CommandRunner
import me.shadow.antimatter.runtime.Userland
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class RuntimeContractTest {

    @Test
    fun cleanEnvironmentHasOnlyContractVariables() {
        val environment = Userland.cleanEnvironment()
        assertEquals(
            setOf("HOME", "PREFIX", "PATH", "TMPDIR", "TERM", "LANG", "SSL_CERT_FILE"),
            environment.keys,
        )
        assertEquals("xterm-256color", environment["TERM"])
        assertEquals("C.UTF-8", environment["LANG"])
        assertEquals("${Userland.PREFIX_BIN}:/system/bin", environment["PATH"])
    }

    @Test
    fun commandRunnerPassesOnlyCleanEnvironment() {
        val environment = Userland.cleanEnvironment()
        val keys = listOf("HOME", "PREFIX", "PATH", "TMPDIR", "TERM", "LANG", "SSL_CERT_FILE")
        val script = "printf '%s' \"" +
            keys.joinToString("|") { "\$$it" } +
            "\""
        val expected = keys.joinToString("|") { environment.getValue(it) }
        val result = CommandRunner.run(
            command = listOf("/system/bin/sh", "-c", script),
            environment = environment,
            workingDirectory = File("/"),
            timeoutMs = 5_000L,
        )
        assertFalse(result.timedOut)
        assertEquals(0, result.exitCode)
        assertEquals(expected, result.output)
    }
}
