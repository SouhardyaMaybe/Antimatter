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

internal class RecordingTerminalBackend(
    private val initialLines: List<String>? = null,
    private val initialScrollbackLen: Int = 0,
) : TerminalBackend {
    private var nextId = 1L
    val writes = mutableListOf<Pair<Long, String>>()
    val scrolls = mutableListOf<Pair<Long, Int>>()
    private val snapshots = mutableMapOf<Long, TerminalSnapshot>()
    private val revisions = mutableMapOf<Long, Long>()
    private val scrollbackLens = mutableMapOf<Long, Int>()
    private val scrollbackOffsets = mutableMapOf<Long, Int>()

    @Synchronized
    override fun createSession(rows: Int, cols: Int, cwd: String?): Long {
        val id = nextId++
        snapshots[id] = fakeSnapshot(initialLines)
        revisions[id] = 1L
        scrollbackLens[id] = initialScrollbackLen.coerceAtLeast(0)
        scrollbackOffsets[id] = 0
        return id
    }

    override fun closeSession(sessionId: Long): Boolean = true

    override fun write(sessionId: Long, data: String) {
        synchronized(writes) { writes.add(sessionId to data) }
    }

    override fun resize(sessionId: Long, rows: Int, cols: Int) = Unit

    @Synchronized
    override fun scroll(sessionId: Long, offset: Int) {
        synchronized(scrolls) { scrolls.add(sessionId to offset) }
        if (snapshots[sessionId] == null) return
        val clamped = offset.coerceIn(0, scrollbackLens[sessionId] ?: 0)
        scrollbackOffsets[sessionId] = clamped
        revisions[sessionId] = (revisions[sessionId] ?: 0L) + 1L
    }

    @Synchronized
    override fun status(sessionId: Long): TerminalStatus? {
        val base = snapshots[sessionId] ?: return null
        return TerminalStatus(
            revision = revisions[sessionId] ?: base.revision,
            exited = base.exited,
            exitStatus = base.exitStatus,
            scrollbackLen = scrollbackLens[sessionId] ?: 0,
            scrollbackOffset = scrollbackOffsets[sessionId] ?: 0,
        )
    }

    @Synchronized
    override fun snapshot(sessionId: Long): TerminalSnapshot? {
        val base = snapshots[sessionId] ?: return null
        return TerminalSnapshot(
            rows = base.rows,
            cols = base.cols,
            rowCount = base.rowCount,
            cursorRow = base.cursorRow,
            cursorCol = base.cursorCol,
            cursorVisible = base.cursorVisible,
            alternateScreen = base.alternateScreen,
            scrollbackLen = scrollbackLens[sessionId] ?: 0,
            scrollbackOffset = scrollbackOffsets[sessionId] ?: 0,
            applicationCursor = base.applicationCursor,
            bracketedPaste = base.bracketedPaste,
            revision = revisions[sessionId] ?: base.revision,
            exited = base.exited,
            exitStatus = base.exitStatus,
        )
    }

    private fun fakeSnapshot(lines: List<String>?): TerminalSnapshot =
        if (lines != null) {
            testTerminalSnapshot(
                lines = lines,
                rowCount = 24,
                scrollbackLen = initialScrollbackLen.coerceAtLeast(0),
                scrollbackOffset = 0,
                revision = 1L,
            )
        } else {
            val foreground = 0xFFE0E0E0.toInt()
            val background = 0xFF000000.toInt()
            val rows = ArrayList<TerminalRow>(24)
            rows.add(TerminalRow(listOf(TerminalRun("user@antimatter:~$ ", foreground, background, 0))))
            while (rows.size < 24) {
                rows.add(TerminalRow(emptyList()))
            }
            TerminalSnapshot(
                rows = rows,
                cols = 80,
                rowCount = 24,
                cursorRow = 0,
                cursorCol = 20,
                cursorVisible = true,
                alternateScreen = false,
                scrollbackLen = initialScrollbackLen.coerceAtLeast(0),
                scrollbackOffset = 0,
                applicationCursor = false,
                bracketedPaste = false,
                revision = 1L,
                exited = false,
                exitStatus = "",
            )
        }
}

internal fun testTerminalSnapshot(
    lines: List<String>,
    rowCount: Int = 24,
    scrollbackLen: Int = 0,
    scrollbackOffset: Int = 0,
    revision: Long = 1L,
): TerminalSnapshot {
    val foreground = 0xFFE0E0E0.toInt()
    val background = 0xFF000000.toInt()
    val rows = ArrayList<TerminalRow>(rowCount)
    for (line in lines.take(rowCount)) {
        rows.add(
            if (line.isEmpty()) {
                TerminalRow(emptyList())
            } else {
                TerminalRow(listOf(TerminalRun(line, foreground, background, 0)))
            },
        )
    }
    while (rows.size < rowCount) {
        rows.add(TerminalRow(emptyList()))
    }
    return TerminalSnapshot(
        rows = rows,
        cols = 80,
        rowCount = rowCount,
        cursorRow = 0,
        cursorCol = 0,
        cursorVisible = true,
        alternateScreen = false,
        scrollbackLen = scrollbackLen,
        scrollbackOffset = scrollbackOffset,
        applicationCursor = false,
        bracketedPaste = false,
        revision = revision,
        exited = false,
        exitStatus = "",
    )
}
