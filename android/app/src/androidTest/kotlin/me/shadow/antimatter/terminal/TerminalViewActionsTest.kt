package me.shadow.antimatter.terminal

import android.content.Intent
import androidx.compose.ui.text.AnnotatedString
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TerminalViewActionsTest {

    @Test
    fun scrollHelpersClampDragAndConvertFling() {
        assertEquals(0, TerminalScroll.clampOffset(-3, 10))
        assertEquals(10, TerminalScroll.clampOffset(20, 10))
        assertEquals(0, TerminalScroll.clampOffset(5, -2))
        assertEquals(0, TerminalScroll.clampOffset(0, 0))

        assertEquals(3, TerminalScroll.dragOffset(0, 300f, 100f, 10))
        assertEquals(8, TerminalScroll.dragOffset(5, 300f, 100f, 10))
        assertEquals(2, TerminalScroll.dragOffset(5, -300f, 100f, 10))
        assertEquals(0, TerminalScroll.dragOffset(1, -300f, 100f, 10))
        assertEquals(1, TerminalScroll.dragOffset(1, 300f, 0f, 10))
        assertEquals(4, TerminalScroll.dragOffset(10, 300f, 100f, 4))
        assertEquals(0, TerminalScroll.dragOffset(0, Float.NaN, 100f, 10))

        assertEquals(20f, TerminalScroll.flingVelocityLines(2000f, 100f), 0.0001f)
        assertEquals(0f, TerminalScroll.flingVelocityLines(Float.NaN, 100f), 0.0001f)
        assertEquals(0f, TerminalScroll.flingVelocityLines(100f, 0f), 0.0001f)

        val frame = TerminalScroll.nextFlingFrame(0f, 40f, 0.016f, 100)
        assertTrue(frame.offsetLines > 0f)
        assertTrue(frame.velocityLinesPerSecond in 1f..39f)
        assertFalse(frame.finished)

        val downward = TerminalScroll.nextFlingFrame(10f, -40f, 0.016f, 100)
        assertTrue(downward.offsetLines < 10f)
        assertFalse(downward.finished)

        val bounded = TerminalScroll.nextFlingFrame(100f, 40f, 0.016f, 100)
        assertEquals(100f, bounded.offsetLines, 0.0001f)
        assertTrue(bounded.finished)

        val slow = TerminalScroll.nextFlingFrame(5f, 2f, 0.016f, 100)
        assertTrue(slow.finished)

        val hugeStep = TerminalScroll.nextFlingFrame(0f, 10000f, 10f, 10)
        assertEquals(10f, hugeStep.offsetLines, 0.0001f)
        assertTrue(hugeStep.finished)

        assertEquals(
            4,
            TerminalScroll.offsetForFlingFrame(
                TerminalScroll.FlingFrame(offsetLines = 3.6f, velocityLinesPerSecond = 0f, finished = true),
                10,
            ),
        )
    }

    @Test
    fun detectsHttpLinksTrimsTrailingPunctuationAndKeepsBalancedParens() {
        val lines = listOf(
            "visit https://example.com/path?q=1&x=2 now",
            "docs at http://example.org/a_(b)).",
            "(https://example.net/paren_(ok))",
            "https://",
            "plain text",
            "mailto:user@example.com and ftp://example.com",
            "HTTPS://UPPER.example/Path, done",
        )
        val snapshot = testTerminalSnapshot(lines)

        val links = TerminalViewActions.findLinks(snapshot)
        assertEquals(
            listOf(
                "https://example.com/path?q=1&x=2",
                "http://example.org/a_(b)",
                "https://example.net/paren_(ok)",
                "HTTPS://UPPER.example/Path",
            ),
            links.map { it.url },
        )
        assertEquals(listOf(0, 1, 2, 6), links.map { it.row })
        for (link in links) {
            assertEquals(
                link.url,
                lines[link.row].substring(link.startChar, link.endCharExclusive),
            )
        }
    }

    @Test
    fun hitTestingMapsCoordinatesToVisibleLinks() {
        val snapshot = testTerminalSnapshot(
            listOf(
                "prefix https://example.com/path",
                "plain",
                "https://second.test/x",
            ),
        )
        val charWidth = 10f
        val lineHeight = 20f

        val first = TerminalViewActions.linkAt(snapshot, 105f, 5f, charWidth, lineHeight)
        assertEquals("https://example.com/path", first?.url)
        assertEquals(0, first?.row)
        assertEquals(7, first?.startChar)

        assertNull(TerminalViewActions.linkAt(snapshot, 65f, 5f, charWidth, lineHeight))
        assertEquals(
            "https://example.com/path",
            TerminalViewActions.linkAt(snapshot, 75f, 5f, charWidth, lineHeight)?.url,
        )
        assertNull(TerminalViewActions.linkAt(snapshot, 105f, 25f, charWidth, lineHeight))
        assertEquals(
            "https://second.test/x",
            TerminalViewActions.linkAt(snapshot, 35f, 45f, charWidth, lineHeight)?.url,
        )
        assertNull(TerminalViewActions.linkAt(snapshot, -1f, 5f, charWidth, lineHeight))
        assertNull(TerminalViewActions.linkAt(snapshot, 100f, -1f, charWidth, lineHeight))
        assertNull(TerminalViewActions.linkAt(snapshot, 100f, 500f, charWidth, lineHeight))
        assertNull(TerminalViewActions.linkAt(snapshot, 100f, 5f, 0f, lineHeight))
        assertNull(TerminalViewActions.linkAt(snapshot, 100f, 5f, charWidth, 0f))
    }

    @Test
    fun joinsSelectedTextAndBuildsShareAndUrlIntents() {
        val selected = listOf(
            AnnotatedString("first line"),
            AnnotatedString("second"),
        )
        assertEquals("first line\nsecond", TerminalViewActions.selectedTextToShare(selected))
        assertEquals("", TerminalViewActions.selectedTextToShare(emptyList()))

        val shareIntent = TerminalViewActions.buildShareIntent("hello\nworld")
        assertEquals(Intent.ACTION_SEND, shareIntent.action)
        assertEquals("text/plain", shareIntent.type)
        assertEquals("hello\nworld", shareIntent.getStringExtra(Intent.EXTRA_TEXT))

        val openIntent = TerminalViewActions.buildOpenUrlIntent("https://example.com/a?b=1")
        assertEquals(Intent.ACTION_VIEW, openIntent.action)
        assertEquals("https://example.com/a?b=1", openIntent.dataString)
    }

    @Test
    fun shareSelectedTextHonorsEmptySelectionAndSharerResult() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val selected = listOf(AnnotatedString("alpha"), AnnotatedString("beta"))

        var calls = 0
        var sharedText = ""
        val sharer: (android.content.Context, String) -> Boolean = { _, text ->
            calls++
            sharedText = text
            true
        }

        assertFalse(
            TerminalViewActions.shareSelectedText(context, emptyList(), sharer),
        )
        assertEquals(0, calls)

        assertTrue(
            TerminalViewActions.shareSelectedText(context, selected, sharer),
        )
        assertEquals(1, calls)
        assertEquals("alpha\nbeta", sharedText)

        assertFalse(
            TerminalViewActions.shareSelectedText(context, selected) { _, _ -> false },
        )
        assertFalse(TerminalViewActions.shareSelectedText(context, listOf(AnnotatedString("")), sharer))
        assertEquals(1, calls)
        assertFalse(TerminalViewActions.openUrlExternally(context, "file:///tmp/secret"))
        assertFalse(TerminalViewActions.openUrlExternally(context, "javascript:alert(1)"))
        assertFalse(TerminalViewActions.shareTextExternally(context, ""))
    }
}
