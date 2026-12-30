package me.shadow.antimatter.terminal

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.text.AnnotatedString
import me.shadow.antimatter.uniffi.TerminalRow
import me.shadow.antimatter.uniffi.TerminalSnapshot
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.roundToInt

/** Pure scrollback math shared by the terminal gestures and tests. */
object TerminalScroll {
    const val MIN_FLING_VELOCITY_LINES_PER_SECOND = 10f
    const val FLING_DECAY_PER_SECOND = 4f
    private const val MAX_FRAME_SECONDS = 0.05f

    fun clampOffset(offset: Int, scrollbackLen: Int): Int =
        offset.coerceIn(0, scrollbackLen.coerceAtLeast(0))

    /** Positive dragPixels (finger moving down) reveals older scrollback lines. */
    fun dragOffset(
        startOffset: Int,
        dragPixels: Float,
        lineHeightPx: Float,
        scrollbackLen: Int,
    ): Int {
        if (lineHeightPx <= 0f || !dragPixels.isFinite()) {
            return clampOffset(startOffset, scrollbackLen)
        }
        val lineDelta = (dragPixels / lineHeightPx).toInt()
        return clampOffset(startOffset + lineDelta, scrollbackLen)
    }

    fun flingVelocityLines(velocityYPixelsPerSecond: Float, lineHeightPx: Float): Float {
        if (lineHeightPx <= 0f || !velocityYPixelsPerSecond.isFinite()) return 0f
        return velocityYPixelsPerSecond / lineHeightPx
    }

    data class FlingFrame(
        val offsetLines: Float,
        val velocityLinesPerSecond: Float,
        val finished: Boolean,
    )

    fun nextFlingFrame(
        offsetLines: Float,
        velocityLinesPerSecond: Float,
        elapsedSeconds: Float,
        scrollbackLen: Int,
    ): FlingFrame {
        val max = scrollbackLen.coerceAtLeast(0)
        val dt = elapsedSeconds.coerceIn(0f, MAX_FRAME_SECONDS)
        val nextVelocity = velocityLinesPerSecond * exp(-FLING_DECAY_PER_SECOND * dt)
        val delta = if (dt <= 0f) {
            0f
        } else {
            (velocityLinesPerSecond - nextVelocity) / FLING_DECAY_PER_SECOND
        }
        val rawOffset = offsetLines + delta
        val clamped = rawOffset.coerceIn(0f, max.toFloat())
        val reachedBound = clamped != rawOffset
        val finished = reachedBound ||
            abs(nextVelocity) < MIN_FLING_VELOCITY_LINES_PER_SECOND
        return FlingFrame(
            offsetLines = clamped,
            velocityLinesPerSecond = nextVelocity,
            finished = finished,
        )
    }

    fun offsetForFlingFrame(frame: FlingFrame, scrollbackLen: Int): Int =
        clampOffset(frame.offsetLines.roundToInt(), scrollbackLen)
}

/** Link detection, URL opening, and selected-text sharing for the terminal UI. */
object TerminalViewActions {
    data class TerminalLink(
        val row: Int,
        val startChar: Int,
        val endCharExclusive: Int,
        val url: String,
    )

    private val URL_REGEX = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)

    fun rowText(row: TerminalRow): String = buildString {
        row.runs.forEach { run -> append(run.text) }
    }

    fun findLinks(snapshot: TerminalSnapshot): List<TerminalLink> {
        val links = mutableListOf<TerminalLink>()
        snapshot.rows.forEachIndexed { rowIndex, row ->
            links.addAll(findLinksInRow(rowIndex, rowText(row)))
        }
        return links
    }

    fun linkAt(
        snapshot: TerminalSnapshot,
        x: Float,
        y: Float,
        charWidthPx: Float,
        lineHeightPx: Float,
    ): TerminalLink? {
        if (charWidthPx <= 0f || lineHeightPx <= 0f || x < 0f || y < 0f) return null
        val rowIndex = floor(y / lineHeightPx).toInt()
        if (rowIndex !in snapshot.rows.indices) return null
        val text = rowText(snapshot.rows[rowIndex])
        val charIndex = floor(x / charWidthPx).toInt()
        if (charIndex !in text.indices) return null
        return findLinksInRow(rowIndex, text)
            .firstOrNull { charIndex in it.startChar until it.endCharExclusive }
    }

    private fun findLinksInRow(rowIndex: Int, text: String): List<TerminalLink> {
        val links = mutableListOf<TerminalLink>()
        URL_REGEX.findAll(text).forEach { match ->
            val url = trimTrailingUrlPunctuation(match.value)
            if (hasHost(url)) {
                links.add(
                    TerminalLink(
                        row = rowIndex,
                        startChar = match.range.first,
                        endCharExclusive = match.range.first + url.length,
                        url = url,
                    ),
                )
            }
        }
        return links
    }

    private fun trimTrailingUrlPunctuation(raw: String): String {
        var end = raw.length
        while (end > 0) {
            val c = raw[end - 1]
            when {
                c in ".,;:!?" -> end--
                c == ')' && countChar(raw, end, '(') < countChar(raw, end, ')') -> end--
                c == ']' && countChar(raw, end, '[') < countChar(raw, end, ']') -> end--
                c == '}' && countChar(raw, end, '{') < countChar(raw, end, '}') -> end--
                else -> break
            }
        }
        return raw.substring(0, end)
    }

    private fun countChar(text: String, endExclusive: Int, target: Char): Int {
        var count = 0
        for (index in 0 until endExclusive) {
            if (text[index] == target) count++
        }
        return count
    }

    private fun hasHost(url: String): Boolean {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd < 0) return false
        val afterScheme = url.substring(schemeEnd + 3)
        val host = afterScheme
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
        return host.isNotEmpty()
    }

    fun selectedTextToShare(selected: List<AnnotatedString>): String =
        selected.joinToString(separator = "\n") { it.text }

    fun shareSelectedText(
        context: Context,
        selected: List<AnnotatedString>,
        sharer: (Context, String) -> Boolean,
    ): Boolean {
        val text = selectedTextToShare(selected)
        if (text.isEmpty()) return false
        return sharer(context, text)
    }

    fun buildShareIntent(text: String): Intent =
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }

    fun buildOpenUrlIntent(url: String): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse(url))

    fun openUrlExternally(context: Context, url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        return runCatching {
            val intent = buildOpenUrlIntent(url)
            if (context !is Activity) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }.isSuccess
    }

    fun shareTextExternally(context: Context, text: String): Boolean {
        if (text.isEmpty()) return false
        return runCatching {
            val chooser = Intent.createChooser(buildShareIntent(text), "Share selected text")
            if (context !is Activity) {
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
        }.isSuccess
    }
}
