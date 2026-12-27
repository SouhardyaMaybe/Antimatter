package me.shadow.antimatter.runtime

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/** Runs userland processes with an explicit environment, timeout and output cap. */
object CommandRunner {
    data class Result(
        val exitCode: Int,
        val output: String,
        val timedOut: Boolean,
        val truncated: Boolean,
    )

    fun run(
        command: List<String>,
        environment: Map<String, String>,
        workingDirectory: File,
        timeoutMs: Long,
        maxOutputBytes: Int = 64 * 1024,
    ): Result {
        val process = ProcessBuilder(command)
            .directory(workingDirectory)
            .redirectErrorStream(true)
            .apply {
                environment().clear()
                environment().putAll(environment)
            }
            .start()
        process.outputStream.close()

        val captured = ByteArrayOutputStream()
        var truncated = false
        val reader = Thread {
            try {
                process.inputStream.use { stream ->
                    val buffer = ByteArray(4096)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        val remaining = maxOutputBytes - captured.size()
                        if (remaining > 0) {
                            val toWrite = minOf(read, remaining)
                            captured.write(buffer, 0, toWrite)
                            if (toWrite < read) truncated = true
                        } else {
                            truncated = true
                        }
                    }
                }
            } catch (_: Exception) {
                // The stream is closed when the process exits or is destroyed.
            }
        }
        reader.isDaemon = true
        reader.start()

        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
        reader.join(2000)

        val exitCode = if (finished) process.exitValue() else -1
        var text = String(captured.toByteArray(), StandardCharsets.UTF_8)
        if (truncated) {
            text += "\n[output truncated at $maxOutputBytes bytes]"
        }
        return Result(
            exitCode = exitCode,
            output = text,
            timedOut = !finished,
            truncated = truncated,
        )
    }
}
