package me.shadow.antimatter.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.view.KeyEvent as AndroidKeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.shadow.antimatter.uniffi.TerminalRun
import me.shadow.antimatter.uniffi.TerminalSnapshot

private const val ATTR_BOLD = 1
private const val ATTR_ITALIC = 2
private const val ATTR_UNDERLINE = 4
private const val ATTR_DIM = 8
private const val ATTR_CURSOR = 16

private const val INPUT_SENTINEL = "\u200B"
private const val FONT_SIZE_SP = 12
private const val LINE_HEIGHT_SP = 16
private const val CHAR_WIDTH_RATIO = 0.6f
private const val POLL_INTERVAL_MS = 80L

private val TerminalBackground = Color(0xFF101010)
private val TerminalDefaultForeground = Color(0xFFE0E0E0)

private val TerminalTextStyle = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = FONT_SIZE_SP.sp,
    lineHeight = LINE_HEIGHT_SP.sp,
    color = TerminalDefaultForeground,
)

@Composable
fun TerminalPanel(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val tabsState by TerminalRepository.state.collectAsState()
    val activeId = tabsState.activeId
    val activeTab = tabsState.tabs.firstOrNull { it.sessionId == activeId }
        ?: tabsState.tabs.firstOrNull()
    val sessionId = activeTab?.sessionId

    val scope = rememberCoroutineScope()
    val clipboard = remember(context) {
        context.getSystemService(ClipboardManager::class.java)
    }
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current

    var snapshot by remember { mutableStateOf<TerminalSnapshot?>(null) }
    var ctrlPending by remember { mutableStateOf(false) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var inputField by remember(sessionId) {
        mutableStateOf(TextFieldValue(INPUT_SENTINEL, selection = TextRange(INPUT_SENTINEL.length)))
    }

    val charWidthPx = with(density) { FONT_SIZE_SP.sp.toPx() } * CHAR_WIDTH_RATIO
    val lineHeightPx = with(density) { LINE_HEIGHT_SP.sp.toPx() }
    val desiredCols = if (viewportSize.width > 0) {
        (viewportSize.width / charWidthPx).toInt().coerceIn(20, 300)
    } else {
        80
    }
    val desiredRows = if (viewportSize.height > 0) {
        (viewportSize.height / lineHeightPx).toInt().coerceIn(4, 200)
    } else {
        24
    }

    fun send(data: String) {
        val id = sessionId ?: return
        if (data.isEmpty()) return
        if ((snapshot?.scrollbackOffset ?: 0) != 0) {
            TerminalRepository.scroll(id, 0)
        }
        TerminalRepository.write(id, data)
    }

    fun copyVisible() {
        val text = snapshot?.let { current ->
            current.rows.joinToString("\n") { row ->
                row.runs.joinToString("") { it.text }.trimEnd()
            }
        }.orEmpty()
        if (text.isEmpty()) return
        clipboard.setPrimaryClip(ClipData.newPlainText("Antimatter terminal", text))
    }

    fun pasteClipboard() {
        val clip = clipboard.primaryClip ?: return
        if (clip.itemCount == 0) return
        val text = runCatching {
            clip.getItemAt(0).coerceToText(context)?.toString()
        }.getOrNull() ?: return
        if (text.isEmpty()) return
        val payload = TerminalInput.pastePayload(text, snapshot?.bracketedPaste == true)
        send(payload)
    }

    fun pageScroll(direction: Int) {
        val id = sessionId ?: return
        val max = snapshot?.scrollbackLen ?: 0
        val current = snapshot?.scrollbackOffset ?: 0
        val page = ((snapshot?.rowCount ?: 24) - 1).coerceAtLeast(1)
        val next = (current + direction * page).coerceIn(0, max)
        TerminalRepository.scroll(id, next)
    }

    LaunchedEffect(sessionId) {
        snapshot = null
        ctrlPending = false
        if (sessionId != null) {
            snapshot = withContext(Dispatchers.IO) { TerminalRepository.snapshot(sessionId) }
        }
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
                val next = withContext(Dispatchers.IO) { TerminalRepository.snapshot(sessionId) }
                if (next != null) {
                    snapshot = next
                    lastRevision = next.revision
                    lastScrollbackLen = next.scrollbackLen
                    lastScrollbackOffset = next.scrollbackOffset
                }
            }
            delay(POLL_INTERVAL_MS)
        }
    }

    LaunchedEffect(sessionId, desiredCols, desiredRows) {
        if (sessionId != null && viewportSize.width > 0 && viewportSize.height > 0) {
            withContext(Dispatchers.IO) {
                TerminalRepository.resize(sessionId, desiredRows, desiredCols)
            }
        }
    }

    LaunchedEffect(sessionId) {
        if (sessionId != null) {
            withFrameNanos { }
            runCatching { focusRequester.requestFocus() }
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabsState.tabs.forEach { tab ->
                val selected = tab.sessionId == sessionId
                TextButton(
                    onClick = {
                        TerminalRepository.selectTab(tab.sessionId)
                    },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                    modifier = Modifier.height(36.dp),
                    colors = ButtonDefaults.textButtonColors(
                        containerColor = if (selected) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            Color.Transparent
                        },
                        contentColor = if (selected) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    ),
                ) {
                    Text(tab.title, maxLines = 1)
                }
                TextButton(
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                TerminalRepository.closeTab(context.applicationContext, tab.sessionId)
                            }
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                    modifier = Modifier.height(36.dp),
                ) {
                    Text("×")
                }
                Spacer(modifier = Modifier.width(4.dp))
            }
            TextButton(
                onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            TerminalRepository.newTab(context.applicationContext)
                        }
                    }
                },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                modifier = Modifier.height(36.dp),
            ) {
                Text("+ Tab")
            }
        }

        tabsState.error?.let { message ->
            Text(
                text = message,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
        }

        if (sessionId == null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text("Starting terminal…")
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clipToBounds()
                    .background(TerminalBackground)
                    .onSizeChanged { viewportSize = it }
                    .pointerInput(sessionId) {
                        // Detect taps without consuming down/up so long-press
                        // selection inside SelectionContainer keeps working.
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            if (waitForUpOrCancellation() != null) {
                                runCatching { focusRequester.requestFocus() }
                                keyboardController?.show()
                            }
                        }
                    },
            ) {
                BasicTextField(
                    value = inputField,
                    onValueChange = { newValue ->
                        val oldText = inputField.text
                        val newText = newValue.text
                        val commonPrefix = oldText.commonPrefixWith(newText).length
                        val maxSuffix = minOf(
                            oldText.length - commonPrefix,
                            newText.length - commonPrefix,
                        )
                        var commonSuffix = 0
                        while (commonSuffix < maxSuffix &&
                            oldText[oldText.length - 1 - commonSuffix] ==
                            newText[newText.length - 1 - commonSuffix]
                        ) {
                            commonSuffix += 1
                        }
                        val removed = oldText.length - commonPrefix - commonSuffix
                        val insertedEnd = newText.length - commonSuffix
                        val inserted = if (insertedEnd > commonPrefix) {
                            newText.substring(commonPrefix, insertedEnd)
                        } else {
                            ""
                        }
                        if (removed > 0) {
                            repeat(removed) { send(TerminalInput.BACKSPACE) }
                        }
                        if (inserted.isNotEmpty()) {
                            val encoded = TerminalInput.encodeKeyboardInput(inserted, ctrlPending)
                            if (encoded.ctrlConsumed) ctrlPending = false
                            send(encoded.data)
                        }
                        inputField = TextFieldValue(
                            INPUT_SENTINEL,
                            selection = TextRange(INPUT_SENTINEL.length),
                        )
                    },
                    modifier = Modifier
                        .size(1.dp)
                        .alpha(0f)
                        .focusRequester(focusRequester)
                        .onPreviewKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            val applicationCursor = snapshot?.applicationCursor == true
                            if (event.isCtrlPressed) {
                                val keyCode = event.nativeKeyEvent.keyCode
                                val control = if (
                                    keyCode in AndroidKeyEvent.KEYCODE_A..AndroidKeyEvent.KEYCODE_Z
                                ) {
                                    TerminalInput.controlCodeFor(
                                        'A' + (keyCode - AndroidKeyEvent.KEYCODE_A),
                                    )
                                } else {
                                    val codePoint = event.utf16CodePoint
                                    if (codePoint in 32..126) {
                                        TerminalInput.controlCodeFor(codePoint.toChar())
                                    } else {
                                        null
                                    }
                                }
                                if (control != null) {
                                    ctrlPending = false
                                    send(control.toString())
                                    return@onPreviewKeyEvent true
                                }
                            }
                            val data = when (event.key) {
                                Key.DirectionUp -> TerminalInput.arrowKey(
                                    TerminalInput.Arrow.UP,
                                    applicationCursor,
                                )

                                Key.DirectionDown -> TerminalInput.arrowKey(
                                    TerminalInput.Arrow.DOWN,
                                    applicationCursor,
                                )

                                Key.DirectionLeft -> TerminalInput.arrowKey(
                                    TerminalInput.Arrow.LEFT,
                                    applicationCursor,
                                )

                                Key.DirectionRight -> TerminalInput.arrowKey(
                                    TerminalInput.Arrow.RIGHT,
                                    applicationCursor,
                                )

                                Key.Enter, Key.NumPadEnter -> TerminalInput.ENTER
                                Key.Backspace -> TerminalInput.BACKSPACE
                                Key.Tab -> TerminalInput.TAB
                                Key.Escape -> TerminalInput.ESC
                                else -> null
                            }
                            if (data != null) {
                                send(data)
                                true
                            } else {
                                false
                            }
                        },
                    textStyle = TextStyle(color = Color.Transparent, fontSize = 1.sp),
                    cursorBrush = SolidColor(Color.Transparent),
                    keyboardOptions = KeyboardOptions(
                        autoCorrectEnabled = false,
                        keyboardType = KeyboardType.Text,
                        imeAction = ImeAction.None,
                    ),
                )

                if (snapshot == null) {
                    Text(
                        text = "Connecting…",
                        color = TerminalDefaultForeground,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(8.dp),
                    )
                } else {
                    SelectionContainer {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .horizontalScroll(rememberScrollState()),
                        ) {
                            snapshot?.rows?.forEach { row ->
                                TerminalRowContent(row.runs)
                            }
                        }
                    }
                }
            }

            val exitedSnapshot = snapshot?.takeIf { it.exited }
            if (exitedSnapshot != null) {
                Text(
                    text = "Session ended (${exitedSnapshot.exitStatus.ifEmpty { "exited" }})",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                )
            } else if ((snapshot?.scrollbackOffset ?: 0) > 0) {
                Text(
                    text = "Scrollback -${snapshot?.scrollbackOffset} (${snapshot?.scrollbackLen} lines)",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val applicationCursor = snapshot?.applicationCursor == true
                KeyButton("Esc") { send(TerminalInput.ESC) }
                KeyButton("Tab") { send(TerminalInput.TAB) }
                KeyButton(
                    label = "Ctrl",
                    selected = ctrlPending,
                    onClick = { ctrlPending = !ctrlPending },
                )
                KeyButton("Up") {
                    send(TerminalInput.arrowKey(TerminalInput.Arrow.UP, applicationCursor))
                }
                KeyButton("Down") {
                    send(TerminalInput.arrowKey(TerminalInput.Arrow.DOWN, applicationCursor))
                }
                KeyButton("Left") {
                    send(TerminalInput.arrowKey(TerminalInput.Arrow.LEFT, applicationCursor))
                }
                KeyButton("Right") {
                    send(TerminalInput.arrowKey(TerminalInput.Arrow.RIGHT, applicationCursor))
                }
                KeyButton("Ctrl+C") {
                    ctrlPending = false
                    send(TerminalInput.CTRL_C)
                }
                KeyButton("Enter") { send(TerminalInput.ENTER) }
                KeyButton("Bksp") { send(TerminalInput.BACKSPACE) }
                KeyButton("Paste") { pasteClipboard() }
                KeyButton("Copy") { copyVisible() }
                KeyButton("PgUp") { pageScroll(1) }
                KeyButton("PgDn") { pageScroll(-1) }
                KeyButton("Keys") {
                    runCatching { focusRequester.requestFocus() }
                    keyboardController?.show()
                }
            }
        }
    }
}

@Composable
private fun TerminalRowContent(runs: List<TerminalRun>) {
    if (runs.isEmpty()) {
        Text(
            text = " ",
            style = TerminalTextStyle,
            maxLines = 1,
            softWrap = false,
        )
        return
    }
    val builder = AnnotatedString.Builder()
    for (run in runs) {
        val cursor = (run.attrs and ATTR_CURSOR) != 0
        val bold = (run.attrs and ATTR_BOLD) != 0
        val italic = (run.attrs and ATTR_ITALIC) != 0
        val underline = (run.attrs and ATTR_UNDERLINE) != 0
        val dim = (run.attrs and ATTR_DIM) != 0
        val foreground = if (cursor) TerminalBackground else Color(run.fg)
        val background = if (cursor) TerminalDefaultForeground else Color(run.bg)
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
        style = TerminalTextStyle,
        maxLines = 1,
        softWrap = false,
    )
}

@Composable
private fun KeyButton(
    label: String,
    selected: Boolean = false,
    onClick: () -> Unit,
) {
    TextButton(
        onClick = onClick,
        modifier = Modifier.height(36.dp),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
        colors = ButtonDefaults.textButtonColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
            contentColor = if (selected) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
        ),
    ) {
        Text(label, maxLines = 1)
    }
}
