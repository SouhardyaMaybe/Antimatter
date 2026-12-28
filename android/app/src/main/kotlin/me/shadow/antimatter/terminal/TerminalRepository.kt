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

/**
 * In-process registry of terminal tabs. Sessions themselves live in the Rust
 * manager so they survive activity backgrounding and keep the foreground
 * service alive while at least one tab exists.
 */
object TerminalRepository {
    private val lock = Any()
    private val _state = MutableStateFlow(TerminalTabsState())
    val state: StateFlow<TerminalTabsState> = _state.asStateFlow()
    private var nextShellNumber = 1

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
            runCatching { closeTerminalSession(sessionId) }
            val current = _state.value
            val remaining = current.tabs.filterNot { it.sessionId == sessionId }
            val active = if (current.activeId == sessionId) {
                remaining.lastOrNull()?.sessionId
            } else {
                current.activeId
            }
            _state.value = current.copy(tabs = remaining, activeId = active)
            if (remaining.isEmpty()) {
                if (!createTabLocked(context.applicationContext, cwd = null, titleHint = null)) {
                    TerminalService.stop(context.applicationContext)
                }
            } else {
                TerminalService.update(context.applicationContext, remaining.size)
            }
        }
    }

    fun selectTab(sessionId: Long) {
        _state.update { current ->
            if (current.tabs.any { it.sessionId == sessionId }) {
                current.copy(activeId = sessionId)
            } else {
                current
            }
        }
    }

    fun clearError() {
        _state.update { it.copy(error = null) }
    }

    fun write(sessionId: Long, data: String) {
        if (data.isEmpty()) return
        runCatching { terminalWrite(sessionId, data) }
    }

    fun resize(sessionId: Long, rows: Int, cols: Int) {
        runCatching { terminalResize(sessionId, rows, cols) }
    }

    fun scroll(sessionId: Long, offset: Int) {
        runCatching { terminalScroll(sessionId, offset.coerceAtLeast(0)) }
    }

    fun status(sessionId: Long): TerminalStatus? =
        runCatching { terminalStatus(sessionId) }.getOrNull()

    fun snapshot(sessionId: Long): TerminalSnapshot? =
        runCatching { terminalSnapshot(sessionId) }.getOrNull()

    private fun createTabLocked(
        appContext: Context,
        cwd: String?,
        titleHint: String?,
    ): Boolean {
        val number = nextShellNumber
        val title = titleHint?.trim()?.takeIf { it.isNotEmpty() } ?: "shell $number"
        return try {
            val sessionId = createTerminalSession(24, 80, cwd)
            val tab = TerminalTab(sessionId = sessionId, title = title, cwd = cwd)
            nextShellNumber = number + 1
            _state.update { current ->
                current.copy(
                    tabs = current.tabs + tab,
                    activeId = sessionId,
                    error = null,
                )
            }
            TerminalService.update(appContext, _state.value.tabs.size)
            true
        } catch (error: Throwable) {
            val message = error.message?.takeIf { it.isNotBlank() }
                ?: error.javaClass.simpleName
            _state.update { it.copy(error = "Terminal failed to start: $message") }
            false
        }
    }
}
