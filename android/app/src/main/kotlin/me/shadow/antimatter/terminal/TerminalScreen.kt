package me.shadow.antimatter.terminal

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.shadow.antimatter.ui.AppIcon
import me.shadow.antimatter.ui.AppIconKind
import me.shadow.antimatter.ui.IconTapTarget
import me.shadow.antimatter.ui.RoundIconButton
import me.shadow.antimatter.uniffi.TerminalRun
import me.shadow.antimatter.uniffi.TerminalSnapshot
import kotlin.math.abs
import kotlin.math.sign
import kotlin.math.sqrt

private const val ATTR_BOLD = 1
private const val ATTR_ITALIC = 2
private const val ATTR_UNDERLINE = 4
private const val ATTR_DIM = 8
private const val ATTR_CURSOR = 16
private const val DEFAULT_CELL_BG = 0xFF000000.toInt()

private const val DEFAULT_FONT_SIZE_SP = 13f
private const val MIN_FONT_SIZE_SP = 8f
private const val MAX_FONT_SIZE_SP = 28f
private const val CHAR_WIDTH_RATIO = 0.6f
private const val LINE_HEIGHT_RATIO = 1.35f
private const val POLL_INTERVAL_MS = 80L
private const val FAST_SCROLL_POLL_INTERVAL_MS = 16L

private object ShareSelectionMenuKey

private val TerminalBackground = Color.Black
private val TerminalDefaultForeground = Color(0xFFE0E0E0)
private val KeyRowBackground = Color(0xFF181818)
private val KeySelectedBackground = Color(0xFF352747)
private val DrawerBackground = Color(0xFF151515)
private val DrawerSelectedRowBackground = Color(0xFF2D2438)
private val HeaderButtonBackground = Color(0xFF1C1C1C)
private val SelectionHighlight = Color(0xFF6C4AB6)
private val SelectionHandle = Color(0xFFD6B8FF)
private val TerminalSelectionColors = TextSelectionColors(
    handleColor = SelectionHandle,
    backgroundColor = SelectionHighlight,
)

private enum class ModifierKey { CTRL, ALT }

private data class KeySpec(
    val label: String,
    val key: TerminalInput.Key? = null,
    val modifier: ModifierKey? = null,
)

private val RowOneKeys = listOf(
    KeySpec("ESC", TerminalInput.Key.ESC),
    KeySpec("/", TerminalInput.Key.SLASH),
    KeySpec("-", TerminalInput.Key.DASH),
    KeySpec("HOME", TerminalInput.Key.HOME),
    KeySpec("UP", TerminalInput.Key.UP),
    KeySpec("END", TerminalInput.Key.END),
    KeySpec("PGUP", TerminalInput.Key.PGUP),
)

private val RowTwoKeys = listOf(
    KeySpec("TAB", TerminalInput.Key.TAB),
    KeySpec("CTRL", modifier = ModifierKey.CTRL),
    KeySpec("ALT", modifier = ModifierKey.ALT),
    KeySpec("LEFT", TerminalInput.Key.LEFT),
    KeySpec("DOWN", TerminalInput.Key.DOWN),
    KeySpec("RIGHT", TerminalInput.Key.RIGHT),
    KeySpec("PGDN", TerminalInput.Key.PGDN),
)

@Composable
fun TerminalScreen(
    onExit: () -> Unit,
    modifier: Modifier = Modifier,
    urlOpener: ((Context, String) -> Boolean)? = null,
    textSharer: ((Context, String) -> Boolean)? = null,
    onLastSessionExited: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val tabsState by TerminalRepository.state.collectAsState()
    val activeId = tabsState.activeId
    val activeTab = tabsState.tabs.firstOrNull { it.sessionId == activeId }
        ?: tabsState.tabs.firstOrNull()
    val sessionId = activeTab?.sessionId

    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val inputViewRef = remember { arrayOfNulls<TerminalInputView>(1) }

    var snapshot by remember(sessionId) { mutableStateOf<TerminalSnapshot?>(null) }
    var fontSizeSp by remember { mutableFloatStateOf(DEFAULT_FONT_SIZE_SP) }
    var ctrlPending by remember { mutableStateOf(false) }
    var altPending by remember { mutableStateOf(false) }
    var sessionsOpen by remember { mutableStateOf(false) }
    var headerMenuOpen by remember { mutableStateOf(false) }
    var creatingSession by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<TerminalTab?>(null) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var pendingUrl by remember { mutableStateOf<String?>(null) }
    val selectionState = rememberSelectionState()
    val scrollOverrideState = remember(sessionId) { mutableStateOf<Int?>(null) }
    val flingJobRef = remember { arrayOfNulls<Job>(1) }
    val scrollRequestCount = remember { intArrayOf(0) }
    val lastScrollRequestAt = remember { longArrayOf(0L) }

    // Measure the real monospace advance so row layout, PTY columns and URL
    // hit-testing all share the exact same cell geometry.
    val charWidthPx = remember(fontSizeSp, density.density, density.fontScale) {
        val textSizePx = with(density) { fontSizeSp.sp.toPx() }
        val paint = Paint().apply {
            typeface = Typeface.MONOSPACE
            textSize = textSizePx
        }
        val measured = paint.measureText("M")
        if (measured > 0f) measured else textSizePx * CHAR_WIDTH_RATIO
    }
    val lineHeightPx = with(density) { (fontSizeSp * LINE_HEIGHT_RATIO).sp.toPx() }
    val lineHeightDp = with(density) { lineHeightPx.toDp() }
    val effectiveScrollOffset = scrollOverrideState.value ?: snapshot?.scrollbackOffset ?: 0
    val desiredCols = if (viewportSize.width > 0 && charWidthPx > 0f) {
        (viewportSize.width / charWidthPx).toInt().coerceIn(20, 300)
    } else {
        80
    }
    val desiredRows = if (viewportSize.height > 0 && lineHeightPx > 0f) {
        (viewportSize.height / lineHeightPx).toInt().coerceIn(4, 200)
    } else {
        24
    }

    val terminalTextStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = fontSizeSp.sp,
        lineHeight = (fontSizeSp * LINE_HEIGHT_RATIO).sp,
        lineHeightStyle = LineHeightStyle.Default,
        platformStyle = PlatformTextStyle(includeFontPadding = false),
        color = TerminalDefaultForeground,
    )

    fun cancelFling() {
        flingJobRef[0]?.cancel()
        flingJobRef[0] = null
    }

    fun requestScroll(id: Long, target: Int) {
        val max = (snapshot?.scrollbackLen ?: 0).coerceAtLeast(0)
        val clamped = target.coerceIn(0, max)
        scrollRequestCount[0] += 1
        lastScrollRequestAt[0] = System.nanoTime()
        scrollOverrideState.value = clamped
        TerminalRepository.scroll(id, clamped)
    }

    fun startFling(
        id: Long,
        startOffset: Int,
        velocityPxPerSecond: Float,
        lineHeight: Float,
    ) {
        cancelFling()
        var velocity = TerminalScroll.flingVelocityLines(velocityPxPerSecond, lineHeight)
        if (abs(velocity) < TerminalScroll.MIN_FLING_VELOCITY_LINES_PER_SECOND) return
        val job = scope.launch {
            var offsetLines = startOffset.toFloat()
            var lastReported = startOffset
            var lastFrameNanos = withFrameNanos { it }
            while (abs(velocity) >= TerminalScroll.MIN_FLING_VELOCITY_LINES_PER_SECOND) {
                val frameNanos = withFrameNanos { it }
                val dt = ((frameNanos - lastFrameNanos) / 1_000_000_000f)
                    .coerceAtLeast(0f)
                lastFrameNanos = frameNanos
                val max = (snapshot?.scrollbackLen ?: 0).coerceAtLeast(0)
                val frame = TerminalScroll.nextFlingFrame(offsetLines, velocity, dt, max)
                offsetLines = frame.offsetLines
                velocity = frame.velocityLinesPerSecond
                val target = TerminalScroll.offsetForFlingFrame(frame, max)
                if (target != lastReported) {
                    lastReported = target
                    requestScroll(id, target)
                }
                if (frame.finished) break
            }
        }
        flingJobRef[0] = job
    }

    fun writeToActive(data: String) {
        val id = sessionId ?: return
        if (data.isEmpty()) return
        cancelFling()
        val currentOffset = scrollOverrideState.value ?: snapshot?.scrollbackOffset ?: 0
        if (currentOffset != 0) {
            requestScroll(id, 0)
        }
        TerminalRepository.write(id, data)
    }

    fun showKeyboard() {
        if (sessionId != null) {
            inputViewRef[0]?.showKeyboard()
        }
    }

    val currentLineHeightPx by rememberUpdatedState(lineHeightPx)
    val currentScrollOffset by rememberUpdatedState<() -> Int> {
        scrollOverrideState.value ?: snapshot?.scrollbackOffset ?: 0
    }
    val currentScrollbackLen by rememberUpdatedState<() -> Int> {
        (snapshot?.scrollbackLen ?: 0).coerceAtLeast(0)
    }
    val currentRequestScroll by rememberUpdatedState<(Long, Int) -> Unit> { id, target ->
        requestScroll(id, target)
    }
    val currentStartFling by rememberUpdatedState<(Long, Int, Float, Float) -> Unit> {
        id, offset, velocityPxPerSecond, lineHeight ->
        startFling(id, offset, velocityPxPerSecond, lineHeight)
    }
    val currentCancelFling by rememberUpdatedState<() -> Unit> { cancelFling() }
    val currentOnExit by rememberUpdatedState(onExit)
    val currentOnLastSessionExited by rememberUpdatedState(onLastSessionExited)
    val handleTerminalTap by rememberUpdatedState<(Offset) -> Unit> { position ->
        val current = snapshot
        val link = if (current != null) {
            TerminalViewActions.linkAt(
                snapshot = current,
                x = position.x,
                y = position.y,
                charWidthPx = charWidthPx,
                lineHeightPx = lineHeightPx,
            )
        } else {
            null
        }
        if (link != null) {
            pendingUrl = link.url
        } else {
            showKeyboard()
        }
    }

    fun sendKeyRow(
        key: TerminalInput.Key,
        ctrlHeld: Boolean = false,
        altHeld: Boolean = false,
    ) {
        if (sessionId == null) return
        val ctrl = ctrlPending || ctrlHeld
        val alt = altPending || altHeld
        val sequence = TerminalInput.keySequence(
            key = key,
            applicationCursor = snapshot?.applicationCursor == true,
            ctrlPending = ctrl,
            altPending = alt,
        )
        ctrlPending = false
        altPending = false
        writeToActive(sequence)
    }

    fun createSession(fromDrawer: Boolean) {
        if (creatingSession) return
        creatingSession = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    TerminalRepository.newTab(appContext)
                }
            } finally {
                creatingSession = false
                if (fromDrawer) {
                    sessionsOpen = false
                }
            }
        }
    }

    fun closeSession(tab: TerminalTab) {
        if (renameTarget?.sessionId == tab.sessionId) {
            renameTarget = null
        }
        scope.launch {
            withContext(Dispatchers.IO) {
                TerminalRepository.closeTab(appContext, tab.sessionId)
            }
        }
    }

    fun selectSession(tab: TerminalTab) {
        TerminalRepository.selectTab(tab.sessionId)
        sessionsOpen = false
    }

    BackHandler {
        if (sessionsOpen) {
            sessionsOpen = false
        } else {
            onExit()
        }
    }

    LaunchedEffect(sessionId) {
        ctrlPending = false
        altPending = false
        pendingUrl = null
        cancelFling()
        scrollOverrideState.value = null
        selectionState.clear()
        if (sessionId == null) {
            snapshot = null
            inputViewRef[0]?.hideKeyboard()
            return@LaunchedEffect
        }
        snapshot = withContext(Dispatchers.IO) { TerminalRepository.snapshot(sessionId) }
    }

    LaunchedEffect(sessionId) {
        if (sessionId == null) return@LaunchedEffect
        var lastRevision = Long.MIN_VALUE
        var lastScrollbackLen = -1
        var lastScrollbackOffset = -1
        while (true) {
            val status = withContext(Dispatchers.IO) { TerminalRepository.status(sessionId) }
            if (status != null && (
                    status.revision != lastRevision ||
                        status.scrollbackLen != lastScrollbackLen ||
                        status.scrollbackOffset != lastScrollbackOffset
                    )
            ) {
                val requestCountBeforeFetch = scrollRequestCount[0]
                val next = withContext(Dispatchers.IO) { TerminalRepository.snapshot(sessionId) }
                if (next != null) {
                    snapshot = next
                    lastRevision = next.revision
                    lastScrollbackLen = next.scrollbackLen
                    lastScrollbackOffset = next.scrollbackOffset
                    if (scrollOverrideState.value != null &&
                        scrollRequestCount[0] == requestCountBeforeFetch
                    ) {
                        // No newer scroll request arrived while fetching, so the backend's
                        // reported offset is authoritative (matches or was clamped).
                        scrollOverrideState.value = null
                    }
                    if (next.exited) {
                        // The shell ended: close its tab automatically. If this was
                        // the last tab the app returns to the previous screen.
                        withContext(Dispatchers.IO) {
                            TerminalRepository.closeTab(appContext, sessionId)
                        }
                        snapshot = null
                        if (TerminalRepository.state.value.tabs.isEmpty()) {
                            val lastSessionExit = currentOnLastSessionExited
                            if (lastSessionExit != null) {
                                lastSessionExit()
                            } else {
                                currentOnExit()
                            }
                        }
                        return@LaunchedEffect
                    }
                }
            }
            val fastPoll = scrollOverrideState.value != null ||
                flingJobRef[0]?.isActive == true ||
                (System.nanoTime() - lastScrollRequestAt[0]) < 250_000_000L
            delay(if (fastPoll) FAST_SCROLL_POLL_INTERVAL_MS else POLL_INTERVAL_MS)
        }
    }

    LaunchedEffect(sessionId, desiredCols, desiredRows) {
        if (sessionId != null && viewportSize.width > 0 && viewportSize.height > 0) {
            withContext(Dispatchers.IO) {
                TerminalRepository.resize(sessionId, desiredRows, desiredCols)
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(TerminalBackground)
            .testTag("terminal_screen")
            .onPreviewKeyEvent { event ->
                if (sessionId != null && event.key == Key.Tab) {
                    if (event.type == KeyEventType.KeyDown) {
                        sendKeyRow(
                            key = TerminalInput.Key.TAB,
                            ctrlHeld = event.isCtrlPressed,
                            altHeld = event.isAltPressed,
                        )
                    }
                    true
                } else {
                    false
                }
            }
            .pointerInput(sessionsOpen) {
                if (sessionsOpen) return@pointerInput
                val edgeWidth = 48.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (down.position.x >= size.width - edgeWidth) {
                        var totalDx = 0f
                        var totalDy = 0f
                        var opened = false
                        while (!opened) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            totalDx = change.position.x - down.position.x
                            totalDy = change.position.y - down.position.y
                            if (totalDx < -40.dp.toPx() && abs(totalDx) > abs(totalDy) * 1.2f) {
                                opened = true
                                sessionsOpen = true
                                change.consume()
                            }
                        }
                    }
                }
            },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .background(TerminalBackground)
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RoundIconButton(
                    tag = "terminal_back",
                    contentDescription = "Back",
                    icon = AppIconKind.BACK,
                    onClick = onExit,
                    containerColor = HeaderButtonBackground,
                    tint = Color(0xFFE0E0E0),
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = activeTab?.title ?: "Terminal",
                    color = Color(0xFFEDEDED),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box {
                    RoundIconButton(
                        tag = "terminal_menu",
                        contentDescription = "Terminal menu",
                        icon = AppIconKind.MORE,
                        onClick = { headerMenuOpen = true },
                        containerColor = HeaderButtonBackground,
                        tint = Color(0xFFE0E0E0),
                    )
                    DropdownMenu(
                        expanded = headerMenuOpen,
                        onDismissRequest = { headerMenuOpen = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text("Sessions") },
                            onClick = {
                                headerMenuOpen = false
                                sessionsOpen = true
                            },
                            modifier = Modifier.testTag("open_sessions"),
                        )
                        DropdownMenuItem(
                            text = { Text("New session") },
                            onClick = {
                                headerMenuOpen = false
                                createSession(fromDrawer = false)
                            },
                            enabled = !creatingSession,
                            modifier = Modifier.testTag("terminal_new_session"),
                        )
                        DropdownMenuItem(
                            text = { Text("Rename session") },
                            onClick = {
                                headerMenuOpen = false
                                activeTab?.let { renameTarget = it }
                            },
                            enabled = activeTab != null,
                            modifier = Modifier.testTag("terminal_rename"),
                        )
                    }
                }
            }

            tabsState.error?.let { message ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF3A1515))
                        .padding(start = 10.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = message,
                        color = Color(0xFFFFB4AB),
                        fontSize = 11.sp,
                        modifier = Modifier
                            .weight(1f)
                            .padding(vertical = 6.dp),
                    )
                    TextButton(
                        onClick = { TerminalRepository.clearError() },
                        modifier = Modifier.height(32.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFFFDAD6)),
                    ) {
                        Text("Dismiss", fontSize = 11.sp, maxLines = 1)
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(TerminalBackground)
                    .clipToBounds()
                    .testTag("terminal_viewport")
                    .onSizeChanged { viewportSize = it }
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            var lastDistance = 0f
                            var zooming = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.size >= 2) {
                                    val first = pressed[0].position
                                    val second = pressed[1].position
                                    val dx = first.x - second.x
                                    val dy = first.y - second.y
                                    val distance = sqrt(dx * dx + dy * dy)
                                    if (lastDistance > 0f && distance > 0f) {
                                        val zoom = distance / lastDistance
                                        if (zoom != 1f) {
                                            fontSizeSp = (fontSizeSp * zoom).coerceIn(
                                                MIN_FONT_SIZE_SP,
                                                MAX_FONT_SIZE_SP,
                                            )
                                        }
                                    }
                                    lastDistance = distance
                                    zooming = true
                                    pressed.forEach { it.consume() }
                                } else if (zooming || pressed.isEmpty()) {
                                    break
                                } else {
                                    lastDistance = 0f
                                }
                            }
                        }
                    }
                    .pointerInput(sessionId) {
                        val activeSessionId = sessionId ?: return@pointerInput
                        val touchSlop = viewConfiguration.touchSlop
                        val longPressTimeout = viewConfiguration.longPressTimeoutMillis
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            currentCancelFling()
                            val tracker = VelocityTracker()
                            tracker.addPosition(down.uptimeMillis, down.position)
                            val pointerId = down.id
                            var dragging = false
                            var startOffset = 0
                            var lastReportedOffset = 0
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == pointerId } ?: break
                                if (event.changes.count { it.pressed } > 1) break
                                tracker.addPosition(change.uptimeMillis, change.position)
                                if (!change.pressed) {
                                    if (dragging) {
                                        val velocityY = tracker.calculateVelocity().y
                                        currentStartFling(
                                            activeSessionId,
                                            lastReportedOffset,
                                            velocityY,
                                            currentLineHeightPx,
                                        )
                                    } else if (
                                        change.uptimeMillis - down.uptimeMillis < longPressTimeout
                                    ) {
                                        // Text selection/context menus may consume the
                                        // child pointer stream; a short tap still opens
                                        // links or focuses the keyboard.
                                        handleTerminalTap(change.position)
                                    }
                                    break
                                }
                                if (change.isConsumed) {
                                    // A child (for example a selection gesture) owns
                                    // the rest of this pointer stream.
                                    break
                                }
                                if (!dragging) {
                                    if (
                                        change.uptimeMillis - down.uptimeMillis >= longPressTimeout
                                    ) {
                                        break
                                    }
                                    val dx = change.position.x - down.position.x
                                    val dy = change.position.y - down.position.y
                                    if (abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                                        dragging = true
                                        currentCancelFling()
                                        startOffset = currentScrollOffset()
                                        lastReportedOffset = startOffset
                                        val adjustedDy = dy - sign(dy) * touchSlop
                                        val target = TerminalScroll.dragOffset(
                                            startOffset = startOffset,
                                            dragPixels = adjustedDy,
                                            lineHeightPx = currentLineHeightPx,
                                            scrollbackLen = currentScrollbackLen(),
                                        )
                                        if (target != lastReportedOffset) {
                                            lastReportedOffset = target
                                            currentRequestScroll(activeSessionId, target)
                                        }
                                        change.consume()
                                    } else if (abs(dx) > touchSlop && abs(dx) >= abs(dy)) {
                                        break
                                    }
                                } else {
                                    val rawDy = change.position.y - down.position.y
                                    if (abs(rawDy) > touchSlop) {
                                        val adjustedDy = rawDy - sign(rawDy) * touchSlop
                                        val target = TerminalScroll.dragOffset(
                                            startOffset = startOffset,
                                            dragPixels = adjustedDy,
                                            lineHeightPx = currentLineHeightPx,
                                            scrollbackLen = currentScrollbackLen(),
                                        )
                                        if (target != lastReportedOffset) {
                                            lastReportedOffset = target
                                            currentRequestScroll(activeSessionId, target)
                                        }
                                    }
                                    change.consume()
                                }
                            }
                        }
                    },
            ) {
                AndroidView(
                    factory = { viewContext ->
                        TerminalInputView(viewContext).also { view ->
                            inputViewRef[0] = view
                            view.configure(
                                ctrlPending = ctrlPending,
                                altPending = altPending,
                                applicationCursor = snapshot?.applicationCursor == true,
                                onWrite = { data -> writeToActive(data) },
                                onModifiersConsumed = { consumedCtrl, consumedAlt ->
                                    if (consumedCtrl) ctrlPending = false
                                    if (consumedAlt) altPending = false
                                },
                                autoFocus = sessionId != null &&
                                    renameTarget == null &&
                                    !sessionsOpen,
                            )
                        }
                    },
                    update = { view ->
                        view.configure(
                            ctrlPending = ctrlPending,
                            altPending = altPending,
                            applicationCursor = snapshot?.applicationCursor == true,
                            onWrite = { data -> writeToActive(data) },
                            onModifiersConsumed = { consumedCtrl, consumedAlt ->
                                if (consumedCtrl) ctrlPending = false
                                if (consumedAlt) altPending = false
                            },
                            autoFocus = sessionId != null &&
                                renameTarget == null &&
                                !sessionsOpen,
                        )
                    },
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .size(1.dp),
                )

                if (sessionId == null) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            text = "No terminal sessions",
                            color = TerminalDefaultForeground,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 14.sp,
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Button(
                            onClick = { createSession(fromDrawer = false) },
                            enabled = !creatingSession,
                            modifier = Modifier.testTag("empty_new_session"),
                        ) {
                            Text("New session")
                        }
                    }
                } else if (snapshot == null) {
                    Text(
                        text = "Connecting…",
                        color = TerminalDefaultForeground,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(8.dp),
                    )
                } else {
                    val currentSnapshot = snapshot
                    if (currentSnapshot != null) {
                        CompositionLocalProvider(
                            LocalTextSelectionColors provides TerminalSelectionColors,
                        ) {
                            SelectionContainer(
                                state = selectionState,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .appendTextContextMenuComponents {
                                        val selected = selectionState.selectedTexts
                                        if (selected.isNotEmpty()) {
                                            item(
                                                key = ShareSelectionMenuKey,
                                                label = "Share",
                                            ) {
                                                val sharer =
                                                    textSharer ?: TerminalViewActions::shareTextExternally
                                                val shared = TerminalViewActions.shareSelectedText(
                                                    context = context,
                                                    selected = selected,
                                                    sharer = sharer,
                                                )
                                                if (!shared) {
                                                    Toast.makeText(
                                                        context,
                                                        "No app can share text",
                                                        Toast.LENGTH_SHORT,
                                                    ).show()
                                                }
                                                close()
                                                selectionState.clear()
                                            }
                                        }
                                    },
                            ) {
                                Column(modifier = Modifier.fillMaxSize()) {
                                    currentSnapshot.rows.forEach { row ->
                                        TerminalRowContent(
                                            runs = row.runs,
                                            textStyle = terminalTextStyle,
                                            rowHeight = lineHeightDp,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (effectiveScrollOffset > 0) {
                    // Overlay inside the viewport so the indicator never changes
                    // viewport height (a resize would reset vt100 scrollback).
                    Text(
                        text = "Scrollback -$effectiveScrollOffset (${snapshot?.scrollbackLen} lines)",
                        color = Color(0xFFD0D0D0),
                        fontSize = 11.sp,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .background(Color(0xCC000000))
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                            .testTag("scrollback_indicator"),
                    )
                }
            }

            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF2A2A2A)))
            Row(
                modifier = Modifier.fillMaxWidth().height(40.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RowOneKeys.forEach { spec ->
                    TerminalKeyButton(
                        label = spec.label,
                        selected = false,
                        enabled = sessionId != null,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        onClick = {
                            spec.key?.let { sendKeyRow(it) }
                        },
                    )
                }
            }
            Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF2A2A2A)))
            Row(
                modifier = Modifier.fillMaxWidth().height(40.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RowTwoKeys.forEach { spec ->
                    val selected = when (spec.modifier) {
                        ModifierKey.CTRL -> ctrlPending
                        ModifierKey.ALT -> altPending
                        null -> false
                    }
                    TerminalKeyButton(
                        label = spec.label,
                        selected = selected,
                        enabled = sessionId != null,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        onClick = {
                            when (spec.modifier) {
                                ModifierKey.CTRL -> ctrlPending = !ctrlPending
                                ModifierKey.ALT -> altPending = !altPending
                                null -> spec.key?.let { sendKeyRow(it) }
                            }
                        },
                    )
                }
            }
        }

        if (sessionsOpen) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(Color(0x99000000))
                    .pointerInput(Unit) {
                        detectTapGestures { sessionsOpen = false }
                    },
            )
            Surface(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .fillMaxWidth(0.86f)
                    .testTag("sessions_drawer"),
                color = DrawerBackground,
                contentColor = Color(0xFFE8E8E8),
                shadowElevation = 8.dp,
                shape = RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .safeDrawingPadding()
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Sessions",
                            color = Color(0xFFF0F0F0),
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        IconTapTarget(
                            tag = "sessions_close",
                            contentDescription = "Close sessions",
                            icon = AppIconKind.CLOSE,
                            onClick = { sessionsOpen = false },
                            tint = Color(0xFFBDBDBD),
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !creatingSession) {
                                createSession(fromDrawer = true)
                            }
                            .testTag("sessions_new_session")
                            .padding(horizontal = 4.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppIcon(AppIconKind.PLUS, tint = Color(0xFFD6B8FF))
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = "New session",
                            color = Color(0xFFE8DDFF),
                            fontSize = 14.sp,
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(Color(0xFF2A2A2A)),
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    if (tabsState.tabs.isEmpty()) {
                        Text(
                            text = "No sessions",
                            color = Color(0xFFA0A0A0),
                            fontSize = 13.sp,
                            modifier = Modifier.padding(8.dp),
                        )
                    } else {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .verticalScroll(rememberScrollState()),
                        ) {
                            tabsState.tabs.forEach { tab ->
                                SessionRow(
                                    tab = tab,
                                    selected = tab.sessionId == sessionId,
                                    onSelect = { selectSession(tab) },
                                    onRename = { renameTarget = tab },
                                    onClose = { closeSession(tab) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val renameSession = renameTarget?.let { target ->
        tabsState.tabs.firstOrNull { it.sessionId == target.sessionId }
    }
    if (renameSession != null) {
        RenameSessionDialog(
            initialTitle = renameSession.title,
            onDismiss = { renameTarget = null },
            onConfirm = { newTitle ->
                if (TerminalRepository.renameTab(renameSession.sessionId, newTitle)) {
                    renameTarget = null
                }
            },
        )
    }

    val urlToOpen = pendingUrl
    if (urlToOpen != null) {
        AlertDialog(
            onDismissRequest = { pendingUrl = null },
            title = { Text("Open link?") },
            text = {
                Column {
                    Text(
                        text = "Open this address in your browser?",
                        fontSize = 13.sp,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = urlToOpen,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp,
                        modifier = Modifier.testTag("url_dialog_address"),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingUrl = null
                        val opener = urlOpener ?: TerminalViewActions::openUrlExternally
                        if (!opener(context, urlToOpen)) {
                            Toast.makeText(
                                context,
                                "No app can open this link",
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                    },
                    modifier = Modifier.testTag("url_dialog_open"),
                ) {
                    Text("Open")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingUrl = null },
                    modifier = Modifier.testTag("url_dialog_cancel"),
                ) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun TerminalKeyButton(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .background(if (selected) KeySelectedBackground else KeyRowBackground)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = when {
                !enabled -> Color(0xFF555555)
                selected -> Color(0xFFE8D5FF)
                else -> Color(0xFFD8D8D8)
            },
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun SessionRow(
    tab: TerminalTab,
    selected: Boolean,
    onSelect: () -> Unit,
    onRename: () -> Unit,
    onClose: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (selected) DrawerSelectedRowBackground else Color.Transparent)
            .clickable(onClick = onSelect)
            .padding(start = 12.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = tab.title,
            color = if (selected) Color(0xFFD6B8FF) else Color(0xFFE0E0E0),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 14.dp),
        )
        Box {
            IconTapTarget(
                tag = "session_menu_${tab.sessionId}",
                contentDescription = "Session actions",
                icon = AppIconKind.MORE,
                onClick = { menuOpen = true },
                tint = Color(0xFFBDBDBD),
            )
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
            ) {
                DropdownMenuItem(
                    text = { Text("Rename") },
                    onClick = {
                        menuOpen = false
                        onRename()
                    },
                    modifier = Modifier.testTag("session_rename"),
                )
                DropdownMenuItem(
                    text = { Text("Close") },
                    onClick = {
                        menuOpen = false
                        onClose()
                    },
                    modifier = Modifier.testTag("session_close"),
                )
            }
        }
    }
}

@Composable
private fun RenameSessionDialog(
    initialTitle: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by remember(initialTitle) { mutableStateOf(initialTitle) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename session") },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text("Session name") },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("rename_input"),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(value) },
                enabled = value.isNotBlank(),
                modifier = Modifier.testTag("rename_save"),
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
private fun TerminalRowContent(
    runs: List<TerminalRun>,
    textStyle: TextStyle,
    rowHeight: androidx.compose.ui.unit.Dp,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(rowHeight),
    ) {
        if (runs.isEmpty()) {
            Text(
                text = " ",
                style = textStyle,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
            )
        } else {
            val builder = AnnotatedString.Builder()
            for (run in runs) {
                val cursor = (run.attrs and ATTR_CURSOR) != 0
                val bold = (run.attrs and ATTR_BOLD) != 0
                val italic = (run.attrs and ATTR_ITALIC) != 0
                val underline = (run.attrs and ATTR_UNDERLINE) != 0
                val dim = (run.attrs and ATTR_DIM) != 0
                val foreground = if (cursor) TerminalBackground else Color(run.fg)
                val background = when {
                    cursor -> TerminalDefaultForeground
                    run.bg == DEFAULT_CELL_BG -> Color.Unspecified
                    else -> Color(run.bg)
                }
                val span = SpanStyle(
                    color = if (dim && !cursor) foreground.copy(alpha = 0.65f) else foreground,
                    background = background,
                    fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
                    fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
                    textDecoration = if (underline) TextDecoration.Underline else null,
                )
                builder.pushStyle(span)
                builder.append(run.text)
                builder.pop()
            }
            Text(
                text = builder.toAnnotatedString(),
                style = textStyle,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
            )
        }
    }
}
