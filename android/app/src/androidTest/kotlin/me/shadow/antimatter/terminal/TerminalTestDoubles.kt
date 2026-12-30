package me.shadow.antimatter.terminal

import android.content.Context
import me.shadow.antimatter.uniffi.TerminalRow
import me.shadow.antimatter.uniffi.TerminalRun
import me.shadow.antimatter.uniffi.TerminalSnapshot
import me.shadow.antimatter.uniffi.TerminalStatus

internal class NoopTerminalServiceGateway : TerminalServiceGateway {
    override fun update(context: Context, sessionCount: Int) = Unit
    override fun stop(context: Context) = Unit
}

internal class RecordingTerminalBackend : TerminalBackend {
    private var nextId = 1L
    val writes = mutableListOf<Pair<Long, String>>()
    private val snapshots = mutableMapOf<Long, TerminalSnapshot>()

    @Synchronized
    override fun createSession(rows: Int, cols: Int, cwd: String?): Long {
        val id = nextId++
        snapshots[id] = fakeSnapshot()
        return id
    }

    override fun closeSession(sessionId: Long): Boolean = true

    override fun write(sessionId: Long, data: String) {
        synchronized(writes) { writes.add(sessionId to data) }
    }

    override fun resize(sessionId: Long, rows: Int, cols: Int) = Unit

    override fun scroll(sessionId: Long, offset: Int) = Unit

    override fun status(sessionId: Long): TerminalStatus =
        TerminalStatus(
            revision = 1L,
            exited = false,
            exitStatus = "",
            scrollbackLen = 0,
            scrollbackOffset = 0,
        )

    @Synchronized
    override fun snapshot(sessionId: Long): TerminalSnapshot? = snapshots[sessionId]

    private fun fakeSnapshot(): TerminalSnapshot {
        val foreground = 0xFFE0E0E0.toInt()
        val background = 0xFF000000.toInt()
        val rows = ArrayList<TerminalRow>(24)
        rows.add(TerminalRow(listOf(TerminalRun("user@antimatter:~$ ", foreground, background, 0))))
        while (rows.size < 24) {
            rows.add(TerminalRow(emptyList()))
        }
        return TerminalSnapshot(
            rows = rows,
            cols = 80,
            rowCount = 24,
            cursorRow = 0,
            cursorCol = 20,
            cursorVisible = true,
            alternateScreen = false,
            scrollbackLen = 0,
            scrollbackOffset = 0,
            applicationCursor = false,
            bracketedPaste = false,
            revision = 1L,
            exited = false,
            exitStatus = "",
        )
    }
}
