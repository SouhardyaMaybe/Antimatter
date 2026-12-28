package me.shadow.antimatter.terminal

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.shadow.antimatter.uniffi.TerminalSnapshot
import me.shadow.antimatter.uniffi.TerminalStatus
import me.shadow.antimatter.uniffi.closeTerminalSession
import me.shadow.antimatter.uniffi.createTerminalSession
import me.shadow.antimatter.uniffi.terminalResize
import me.shadow.antimatter.uniffi.terminalScroll
import me.shadow.antimatter.uniffi.terminalSnapshot
import me.shadow.antimatter.uniffi.terminalStatus
import me.shadow.antimatter.uniffi.terminalWrite

data class TerminalTab(
    val sessionId: Long,
    val title: String,
    val cwd: String?,
)

data class TerminalTabsState(
    val tabs: List<TerminalTab> = emptyList(),
    val activeId: Long? = null,
    val error: String? = null,
)

/** Backend for terminal sessions; replaced by a fake in instrumented tests. */
interface TerminalBackend {
    fun createSession(rows: Int, cols: Int, cwd: String?): Long
    fun closeSession(sessionId: Long): Boolean
    fun write(sessionId: Long, data: String)
    fun resize(sessionId: Long, rows: Int, cols: Int)
    fun scroll(sessionId: Long, offset: Int)
    fun status(sessionId: Long): TerminalStatus?
    fun snapshot(sessionId: Long): TerminalSnapshot?
}

private object RustTerminalBackend : TerminalBackend {
    override fun createSession(rows: Int, cols: Int, cwd: String?): Long =
        createTerminalSession(rows, cols, cwd)

    override fun closeSession(sessionId: Long): Boolean =
        closeTerminalSession(sessionId)

    override fun write(sessionId: Long, data: String) {
        terminalWrite(sessionId, data)
    }

    override fun resize(sessionId: Long, rows: Int, cols: Int) {
        terminalResize(sessionId, rows, cols)
    }

    override fun scroll(sessionId: Long, offset: Int) {
        terminalScroll(sessionId, offset)
    }

    override fun status(sessionId: Long): TerminalStatus? =
        runCatching { terminalStatus(sessionId) }.getOrNull()

    override fun snapshot(sessionId: Long): TerminalSnapshot? =
        runCatching { terminalSnapshot(sessionId) }.getOrNull()
}

/** Foreground-service gateway; replaced by a fake in instrumented tests. */
interface TerminalServiceGateway {
    fun update(context: Context, sessionCount: Int)
    fun stop(context: Context)
}

private object AndroidTerminalServiceGateway : TerminalServiceGateway {
    override fun update(context: Context, sessionCount: Int) {
        TerminalService.update(context, sessionCount)
    }

    override fun stop(context: Context) {
        TerminalService.stop(context)
    }
}

/**
 * In-process registry of terminal sessions. Sessions themselves live in the
 * Rust manager so they survive activity backgrounding and keep the foreground
 * service alive while at least one session exists.
 *
 * Closing the last session deliberately leaves zero sessions; it never
 * auto-creates a replacement shell (which previously leaked a "shell N" tab
 * on every close). Numbering resets only when the registry becomes empty.
 */
object TerminalRepository {
    private val lock = Any()
    private val _state = MutableStateFlow(TerminalTabsState())
    val state: StateFlow<TerminalTabsState> = _state.asStateFlow()
    private var nextShellNumber = 1
    private var backend: TerminalBackend = RustTerminalBackend
    private var serviceGateway: TerminalServiceGateway = AndroidTerminalServiceGateway

    /**
     * Installs fake dependencies for instrumented tests. Existing sessions are
     * closed through the previous backend so tests cannot leak into each other.
     */
    fun installTestHooks(newBackend: TerminalBackend, gateway: TerminalServiceGateway) {
        synchronized(lock) {
            closeCurrentSessionsLocked()
            backend = newBackend
            serviceGateway = gateway
            nextShellNumber = 1
            _state.value = TerminalTabsState()
        }
    }

    /** Restores production dependencies and clears test session state. */
    fun resetTestHooks() {
        synchronized(lock) {
            closeCurrentSessionsLocked()
            backend = RustTerminalBackend
            serviceGateway = AndroidTerminalServiceGateway
            nextShellNumber = 1
            _state.value = TerminalTabsState()
        }
    }

    /** Starts one shell only when no session exists; repeated calls are idempotent. */
    fun ensureStarted(context: Context) {
        synchronized(lock) {
            if (_state.value.tabs.isEmpty()) {
                createTabLocked(context.applicationContext, cwd = null, titleHint = null)
            }
        }
    }

    fun newTab(context: Context, cwd: String? = null, titleHint: String? = null): Boolean {
        synchronized(lock) {
            return createTabLocked(context.applicationContext, cwd, titleHint)
        }
    }

    fun openProject(context: Context, title: String, cwd: String): Boolean =
        newTab(context, cwd = cwd, titleHint = title)

    fun closeTab(context: Context, sessionId: Long) {
        synchronized(lock) {
            val current = _state.value
            if (current.tabs.none { it.sessionId == sessionId }) return
            runCatching { backend.closeSession(sessionId) }
            val remaining = current.tabs.filterNot { it.sessionId == sessionId }
            if (remaining.isEmpty()) {
                nextShellNumber = 1
                _state.value = current.copy(tabs = emptyList(), activeId = null)
                runCatching { serviceGateway.stop(context.applicationContext) }
            } else {
                val active = if (current.activeId == sessionId ||
                    remaining.none { it.sessionId == current.activeId }
                ) {
                    remaining.last().sessionId
                } else {
                    current.activeId
                }
                _state.value = current.copy(tabs = remaining, activeId = active)
                runCatching { serviceGateway.update(context.applicationContext, remaining.size) }
            }
        }
    }

    /** Ends every session (notification Exit and close-all action). */
    fun closeAll(context: Context) {
        synchronized(lock) {
            closeCurrentSessionsLocked()
            nextShellNumber = 1
            _state.value = TerminalTabsState()
            runCatching { serviceGateway.stop(context.applicationContext) }
        }
    }

    fun selectTab(sessionId: Long) {
        synchronized(lock) {
            val current = _state.value
            if (current.tabs.any { it.sessionId == sessionId }) {
                _state.value = current.copy(activeId = sessionId)
            }
        }
    }

    fun renameTab(sessionId: Long, title: String): Boolean {
        val trimmed = title.trim()
        if (trimmed.isEmpty()) return false
        synchronized(lock) {
            val current = _state.value
            if (current.tabs.none { it.sessionId == sessionId }) return false
            _state.value = current.copy(
                tabs = current.tabs.map { tab ->
                    if (tab.sessionId == sessionId) tab.copy(title = trimmed) else tab
                },
            )
            return true
        }
    }

    fun clearError() {
        _state.update { it.copy(error = null) }
    }

    fun write(sessionId: Long, data: String) {
        if (data.isEmpty()) return
        val target = synchronized(lock) { backend }
        runCatching { target.write(sessionId, data) }
    }

    fun resize(sessionId: Long, rows: Int, cols: Int) {
        val target = synchronized(lock) { backend }
        runCatching { target.resize(sessionId, rows, cols) }
    }

    fun scroll(sessionId: Long, offset: Int) {
        val target = synchronized(lock) { backend }
        runCatching { target.scroll(sessionId, offset.coerceAtLeast(0)) }
    }

    fun status(sessionId: Long): TerminalStatus? {
        val target = synchronized(lock) { backend }
        return runCatching { target.status(sessionId) }.getOrNull()
    }

    fun snapshot(sessionId: Long): TerminalSnapshot? {
        val target = synchronized(lock) { backend }
        return runCatching { target.snapshot(sessionId) }.getOrNull()
    }

    private fun closeCurrentSessionsLocked() {
        for (tab in _state.value.tabs) {
            runCatching { backend.closeSession(tab.sessionId) }
        }
    }

    private fun createTabLocked(
        appContext: Context,
        cwd: String?,
        titleHint: String?,
    ): Boolean {
        val number = nextShellNumber
        val title = titleHint?.trim()?.takeIf { it.isNotEmpty() } ?: "shell $number"
        val sessionId = try {
            backend.createSession(24, 80, cwd)
        } catch (error: Throwable) {
            val message = error.message?.takeIf { it.isNotBlank() }
                ?: error.javaClass.simpleName
            _state.update { it.copy(error = "Terminal failed to start: $message") }
            return false
        }
        val tab = TerminalTab(sessionId = sessionId, title = title, cwd = cwd)
        nextShellNumber = number + 1
        _state.update { current ->
            current.copy(
                tabs = current.tabs + tab,
                activeId = sessionId,
                error = null,
            )
        }
        // Service update failure must never orphan or duplicate a live session.
        runCatching { serviceGateway.update(appContext, _state.value.tabs.size) }
        return true
    }
}
