package me.shadow.antimatter.terminal

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.shadow.antimatter.uniffi.TerminalSnapshot
import me.shadow.antimatter.uniffi.TerminalStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TerminalRepositoryTest {

    private class FakeBackend : TerminalBackend {
        var nextSessionId = 100L
        val created = mutableListOf<Long>()
        val closed = mutableListOf<Long>()
        val writes = mutableListOf<Pair<Long, String>>()
        val resizes = mutableListOf<Triple<Long, Int, Int>>()
        val scrolls = mutableListOf<Pair<Long, Int>>()
        var failCreateMessage: String? = null

        override fun createSession(rows: Int, cols: Int, cwd: String?): Long {
            failCreateMessage?.let { message -> throw IllegalStateException(message) }
            val id = nextSessionId++
            created.add(id)
            return id
        }

        override fun closeSession(sessionId: Long): Boolean {
            closed.add(sessionId)
            return true
        }

        override fun write(sessionId: Long, data: String) {
            writes.add(sessionId to data)
        }

        override fun resize(sessionId: Long, rows: Int, cols: Int) {
            resizes.add(Triple(sessionId, rows, cols))
        }

        override fun scroll(sessionId: Long, offset: Int) {
            scrolls.add(sessionId to offset)
        }

        override fun status(sessionId: Long): TerminalStatus? = null

        override fun snapshot(sessionId: Long): TerminalSnapshot? = null
    }

    private class FakeGateway : TerminalServiceGateway {
        val updates = mutableListOf<Int>()
        val stops = mutableListOf<Context>()
        var failUpdates = false
        var failStops = false

        override fun update(context: Context, sessionCount: Int) {
            if (failUpdates) throw IllegalStateException("service update failed")
            updates.add(sessionCount)
        }

        override fun stop(context: Context) {
            if (failStops) throw IllegalStateException("service stop failed")
            stops.add(context)
        }
    }

    private lateinit var context: Context
    private lateinit var backend: FakeBackend
    private lateinit var gateway: FakeGateway

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        backend = FakeBackend()
        gateway = FakeGateway()
        TerminalRepository.installTestHooks(backend, gateway)
    }

    @After
    fun tearDown() {
        TerminalRepository.resetTestHooks()
    }

    @Test
    fun closingLastSessionLeavesZeroTabsAndResetsNumbering() {
        assertTrue(TerminalRepository.newTab(context))
        val first = TerminalRepository.state.value
        assertEquals(1, first.tabs.size)
        assertEquals("shell 1", first.tabs.single().title)
        assertEquals(first.tabs.single().sessionId, first.activeId)
        assertEquals(listOf(1), gateway.updates)
        assertTrue(gateway.stops.isEmpty())

        TerminalRepository.closeTab(context, first.tabs.single().sessionId)
        val afterClose = TerminalRepository.state.value
        assertTrue(afterClose.tabs.isEmpty())
        assertNull(afterClose.activeId)
        assertEquals(1, backend.created.size)
        assertEquals(listOf(first.tabs.single().sessionId), backend.closed)
        assertEquals(1, gateway.stops.size)
        assertTrue(gateway.updates.none { it == 0 })

        // Regression for the old auto-recreate bug that left "shell 13" after
        // repeatedly closing the only tab.
        for (cycle in 2..13) {
            assertTrue(TerminalRepository.newTab(context))
            val state = TerminalRepository.state.value
            assertEquals(1, state.tabs.size)
            assertEquals("shell 1", state.tabs.single().title)
            assertEquals(cycle, backend.created.size)
            TerminalRepository.closeTab(context, state.tabs.single().sessionId)
            assertTrue(TerminalRepository.state.value.tabs.isEmpty())
            assertEquals(cycle, gateway.stops.size)
        }
        assertEquals(13, backend.created.size)
        assertEquals(13, backend.closed.size)
    }

    @Test
    fun ensureStartedIsIdempotentAndProjectTabsUseTitleHint() {
        TerminalRepository.ensureStarted(context)
        TerminalRepository.ensureStarted(context)
        assertEquals(1, backend.created.size)
        assertEquals("shell 1", TerminalRepository.state.value.tabs.single().title)

        assertTrue(TerminalRepository.openProject(context, "demo", "/tmp/demo"))
        val state = TerminalRepository.state.value
        assertEquals(2, state.tabs.size)
        val projectTab = state.tabs.last()
        assertEquals("demo", projectTab.title)
        assertEquals("/tmp/demo", projectTab.cwd)
        assertEquals(projectTab.sessionId, state.activeId)
        assertEquals(listOf(1, 2), gateway.updates)

        TerminalRepository.closeTab(context, projectTab.sessionId)
        val afterProjectClose = TerminalRepository.state.value
        assertEquals(1, afterProjectClose.tabs.size)
        assertEquals("shell 1", afterProjectClose.tabs.single().title)
        assertEquals(afterProjectClose.tabs.single().sessionId, afterProjectClose.activeId)
        assertEquals(listOf(1, 2, 1), gateway.updates)
        // No stop happened when one session remained.
        assertTrue(gateway.stops.isEmpty())
    }

    @Test
    fun closeAllStopsServiceAndClosesEverySession() {
        assertTrue(TerminalRepository.newTab(context))
        assertTrue(TerminalRepository.newTab(context))
        val ids = TerminalRepository.state.value.tabs.map { it.sessionId }

        TerminalRepository.closeAll(context)

        val state = TerminalRepository.state.value
        assertTrue(state.tabs.isEmpty())
        assertNull(state.activeId)
        assertEquals(ids, backend.closed)
        assertEquals(1, gateway.stops.size)
        assertTrue(gateway.updates.none { it == 0 })

        assertTrue(TerminalRepository.newTab(context))
        assertEquals("shell 1", TerminalRepository.state.value.tabs.single().title)
    }

    @Test
    fun renameTabTrimsAndRejectsBlankOrUnknownSessions() {
        assertTrue(TerminalRepository.newTab(context))
        val id = TerminalRepository.state.value.tabs.single().sessionId

        assertTrue(TerminalRepository.renameTab(id, "  Renamed session  "))
        assertEquals("Renamed session", TerminalRepository.state.value.tabs.single().title)
        assertFalse(TerminalRepository.renameTab(id, "   "))
        assertEquals("Renamed session", TerminalRepository.state.value.tabs.single().title)
        assertFalse(TerminalRepository.renameTab(id + 999, "Other"))
        assertEquals("Renamed session", TerminalRepository.state.value.tabs.single().title)
    }

    @Test
    fun createFailureReportsErrorWithoutLeakingSessionOrConsumingNumber() {
        backend.failCreateMessage = "boom"
        assertFalse(TerminalRepository.newTab(context))
        val failed = TerminalRepository.state.value
        assertTrue(failed.tabs.isEmpty())
        assertNull(failed.activeId)
        assertTrue(failed.error?.contains("Terminal failed to start: boom") == true)
        assertTrue(gateway.updates.isEmpty())

        TerminalRepository.clearError()
        assertNull(TerminalRepository.state.value.error)
        backend.failCreateMessage = null
        assertTrue(TerminalRepository.newTab(context))
        assertEquals("shell 1", TerminalRepository.state.value.tabs.single().title)
        assertNull(TerminalRepository.state.value.error)
    }

    @Test
    fun serviceGatewayFailuresDoNotBreakSessionLifecycle() {
        gateway.failUpdates = true
        assertTrue(TerminalRepository.newTab(context))
        assertEquals(1, TerminalRepository.state.value.tabs.size)
        assertNull(TerminalRepository.state.value.error)

        gateway.failUpdates = false
        assertTrue(TerminalRepository.newTab(context))
        assertEquals(listOf(2), gateway.updates)

        gateway.failStops = true
        TerminalRepository.closeAll(context)
        assertTrue(TerminalRepository.state.value.tabs.isEmpty())
        assertEquals(2, backend.closed.size)
    }

    @Test
    fun repositoryDelegatesToBackendAndExposesSelectedTab() {
        assertTrue(TerminalRepository.newTab(context))
        val first = TerminalRepository.state.value.tabs.single().sessionId
        assertTrue(TerminalRepository.newTab(context))
        val second = TerminalRepository.state.value.tabs.last().sessionId

        TerminalRepository.selectTab(first)
        assertEquals(first, TerminalRepository.state.value.activeId)
        TerminalRepository.selectTab(second + 100)
        assertEquals(first, TerminalRepository.state.value.activeId)

        TerminalRepository.write(second, "echo hi\r")
        TerminalRepository.resize(second, 40, 100)
        TerminalRepository.scroll(second, -5)
        TerminalRepository.scroll(second, 12)
        assertEquals(listOf(second to "echo hi\r"), backend.writes)
        assertEquals(listOf(Triple(second, 40, 100)), backend.resizes)
        assertEquals(listOf(second to 0, second to 12), backend.scrolls)
        assertNull(TerminalRepository.status(second))
        assertNull(TerminalRepository.snapshot(second))
    }
}
