package me.shadow.antimatter.terminal

import android.content.Context
import android.graphics.Color
import android.text.Editable
import android.text.InputType
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager

/**
 * Dedicated terminal IME input view.
 *
 * Compose only updates callbacks/modifier flags on this long-lived View. The
 * View caches one [InputConnection] instance and returns it from every
 * `onCreateInputConnection` call, so recomposition, snapshot polling, or
 * session updates never reset Gboard's editor state. Text is kept in a local
 * composing buffer and only written to the PTY when committed/finished, which
 * prevents duplicated or lost characters. It does not use TextView's
 * auto-show behavior; [showKeyboard] is called only for an explicit terminal
 * tap or the Keyboard button. The terminal screen keeps this view focused
 * while a session is active so hardware keys (including Tab) reach the shell
 * instead of Compose focus traversal.
 */
class TerminalInputView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    private var ctrlPending = false
    private var altPending = false
    private var applicationCursor = false
    private var onWrite: (String) -> Unit = {}
    private var onModifiersConsumed: (Boolean, Boolean) -> Unit = { _, _ -> }
    private val composition = StringBuilder()
    private val stableInputConnection = TerminalInputConnection()
    private var autoFocus = false
    private var pendingFocusRequest = false
    private var focusRetryCount = 0
    private val focusRetryRunnable = Runnable { attemptFocus() }

    /** Number of times the framework requested a connection; the same instance is always returned. */
    var inputConnectionRequestCount: Int = 0
        private set

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(Color.TRANSPARENT)
    }

    /**
     * Updates callbacks and sticky modifier state without touching editor state.
     *
     * When [autoFocus] becomes true (active session, no drawer/dialog), the view requests
     * focus once it is attached and laid out, then never steals focus again until [autoFocus]
     * transitions false -> true. This is driven by AndroidView's factory/update lifecycle
     * rather than a composition effect so focus cannot be requested before layout or lost
     * to first-layout timing.
     */
    fun configure(
        ctrlPending: Boolean,
        altPending: Boolean,
        applicationCursor: Boolean,
        onWrite: (String) -> Unit,
        onModifiersConsumed: (Boolean, Boolean) -> Unit,
        autoFocus: Boolean = false,
    ) {
        this.ctrlPending = ctrlPending
        this.altPending = altPending
        this.applicationCursor = applicationCursor
        this.onWrite = onWrite
        this.onModifiersConsumed = onModifiersConsumed
        updateAutoFocus(autoFocus)
    }

    private fun updateAutoFocus(enabled: Boolean) {
        if (autoFocus == enabled) return
        autoFocus = enabled
        if (enabled) {
            pendingFocusRequest = true
            focusRetryCount = 0
            attemptFocus()
        } else {
            pendingFocusRequest = false
            focusRetryCount = 0
            removeCallbacks(focusRetryRunnable)
        }
    }

    private fun attemptFocus() {
        if (!autoFocus || !pendingFocusRequest) return
        if (hasFocus()) {
            pendingFocusRequest = false
            focusRetryCount = 0
            removeCallbacks(focusRetryRunnable)
            return
        }
        if (isAttachedToWindow && width > 0 && height > 0 && requestFocus()) {
            pendingFocusRequest = false
            focusRetryCount = 0
            removeCallbacks(focusRetryRunnable)
            return
        }
        scheduleFocusRetry()
    }

    private fun scheduleFocusRetry() {
        if (!pendingFocusRequest || !isAttachedToWindow || focusRetryCount >= MAX_FOCUS_RETRIES) {
            return
        }
        focusRetryCount += 1
        removeCallbacks(focusRetryRunnable)
        postDelayed(focusRetryRunnable, FOCUS_RETRY_DELAY_MS)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (autoFocus && pendingFocusRequest) {
            focusRetryCount = 0
            attemptFocus()
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(focusRetryRunnable)
        super.onDetachedFromWindow()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (autoFocus && pendingFocusRequest) {
            attemptFocus()
        }
    }

    /** Explicitly focuses the view and shows the IME when the user asks for it. */
    fun showKeyboard() {
        if (!hasFocus()) requestFocusFromTouch()
        val imm = context.getSystemService(InputMethodManager::class.java) ?: return
        val shown = imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
        if (!shown) {
            post {
                if (isAttachedToWindow) {
                    imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
    }

    /** Explicitly hides the IME (used when no session remains). */
    fun hideKeyboard() {
        if (!isAttachedToWindow) return
        val imm = context.getSystemService(InputMethodManager::class.java) ?: return
        imm.hideSoftInputFromWindow(windowToken, 0)
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        inputConnectionRequestCount += 1
        // Gboard ignores NO_SUGGESTIONS on TYPE_TEXT_VARIATION_NORMAL and keeps
        // its suggestion strip/autocorrect active. VISIBLE_PASSWORD is what
        // Termux uses to suppress both (AOSP InputAttributes treats it as a
        // password field: suggestions/autocorrect off), while keeping the text
        // class so composition, swipe typing and InputConnection text calls keep
        // working. Do not set MULTI_LINE (changes the IME enter key) and keep
        // only NO_FULLSCREEN in imeOptions (no action flag).
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN
        outAttrs.initialSelStart = 0
        outAttrs.initialSelEnd = 0
        outAttrs.initialCapsMode = 0
        return stableInputConnection
    }

    /**
     * Consume Tab before the IME stage and before early post-IME touch-mode
     * handling or Compose focus traversal. The focused terminal view sends the
     * raw 0x09 byte (or ESC+Tab with Alt) exactly once; key-up is swallowed too.
     */
    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_TAB) {
            return when (event.action) {
                KeyEvent.ACTION_DOWN -> {
                    finishComposition()
                    sendKey(TerminalInput.Key.TAB, event)
                    true
                }
                KeyEvent.ACTION_UP -> true
                else -> super.onKeyPreIme(keyCode, event)
            }
        }
        return super.onKeyPreIme(keyCode, event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (handleKeyEvent(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isHandledKeyCode(keyCode, event)) return true
        return super.onKeyUp(keyCode, event)
    }

    private fun clearStickyModifiers(consumedCtrl: Boolean, consumedAlt: Boolean) {
        if (!consumedCtrl && !consumedAlt) return
        if (consumedCtrl) ctrlPending = false
        if (consumedAlt) altPending = false
        onModifiersConsumed(consumedCtrl, consumedAlt)
    }

    private fun sendEncodedText(text: String, event: KeyEvent? = null) {
        if (text.isEmpty()) return
        val stickyCtrl = ctrlPending
        val stickyAlt = altPending
        val ctrl = stickyCtrl || (event?.isCtrlPressed == true)
        val alt = stickyAlt || (event?.isAltPressed == true)
        val encoded = TerminalInput.encodeKeyboardInput(text, ctrl, alt)
        if (encoded.data.isNotEmpty()) {
            onWrite(encoded.data)
        }
        clearStickyModifiers(stickyCtrl, stickyAlt)
    }

    private fun sendKey(key: TerminalInput.Key, event: KeyEvent? = null) {
        val stickyCtrl = ctrlPending
        val stickyAlt = altPending
        val ctrl = stickyCtrl || (event?.isCtrlPressed == true)
        val alt = stickyAlt || (event?.isAltPressed == true)
        val data = TerminalInput.keySequence(key, applicationCursor, ctrl, alt)
        if (data.isNotEmpty()) {
            onWrite(data)
        }
        clearStickyModifiers(stickyCtrl, stickyAlt)
    }

    private fun sendEnterKey(event: KeyEvent? = null) {
        sendKey(TerminalInput.Key.ENTER, event)
    }

    private fun replaceComposition(text: String) {
        composition.setLength(0)
        composition.append(text)
    }

    private fun commitComposition(text: String) {
        composition.setLength(0)
        if (text.isNotEmpty()) {
            sendEncodedText(text)
        }
    }

    private fun finishComposition() {
        if (composition.isEmpty()) return
        val text = composition.toString()
        composition.setLength(0)
        sendEncodedText(text)
    }

    private fun compositionBeforeCursor(length: Int): String {
        if (length <= 0 || composition.isEmpty()) return ""
        val start = (composition.length - length).coerceAtLeast(0)
        return composition.substring(start)
    }

    private fun deleteAround(beforeLength: Int, afterLength: Int, byCodePoints: Boolean) {
        var remainingBefore = beforeLength.coerceAtLeast(0)
        if (remainingBefore > 0 && composition.isNotEmpty()) {
            val removed = if (byCodePoints) {
                removeCodePointsFromEnd(composition, remainingBefore)
            } else {
                val count = minOf(remainingBefore, composition.length)
                composition.setLength(composition.length - count)
                count
            }
            remainingBefore -= removed
        }
        if (remainingBefore > 0) {
            sendDeletes(remainingBefore, forward = false)
        }
        val remainingAfter = afterLength.coerceAtLeast(0)
        if (remainingAfter > 0) {
            sendDeletes(remainingAfter, forward = true)
        }
    }

    private fun removeCodePointsFromEnd(builder: StringBuilder, count: Int): Int {
        var removed = 0
        while (removed < count && builder.isNotEmpty()) {
            var start = builder.length - 1
            if (Character.isLowSurrogate(builder[start]) &&
                start > 0 &&
                Character.isHighSurrogate(builder[start - 1])
            ) {
                start -= 1
            }
            builder.setLength(start)
            removed += 1
        }
        return removed
    }

    private fun sendDeletes(count: Int, forward: Boolean) {
        if (count <= 0) return
        val stickyCtrl = ctrlPending
        val stickyAlt = altPending
        val data = if (forward) {
            TerminalInput.forwardDeleteSequence(count, stickyCtrl, stickyAlt)
        } else {
            TerminalInput.deleteSequence(count, stickyCtrl, stickyAlt)
        }
        if (data.isNotEmpty()) {
            onWrite(data)
        }
        clearStickyModifiers(stickyCtrl, stickyAlt)
    }

    private fun handleKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_MULTIPLE) {
            val chars = event.characters
            if (!chars.isNullOrEmpty()) {
                finishComposition()
                sendEncodedText(chars)
                return true
            }
            return false
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false

        when (event.keyCode) {
            KeyEvent.KEYCODE_DEL -> {
                deleteAround(1, 0, byCodePoints = false)
                return true
            }
            KeyEvent.KEYCODE_FORWARD_DEL -> {
                deleteAround(0, 1, byCodePoints = false)
                return true
            }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                finishComposition()
                sendEnterKey(event)
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                finishComposition()
                sendKey(TerminalInput.Key.UP, event)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                finishComposition()
                sendKey(TerminalInput.Key.DOWN, event)
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                finishComposition()
                sendKey(TerminalInput.Key.LEFT, event)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                finishComposition()
                sendKey(TerminalInput.Key.RIGHT, event)
                return true
            }
            KeyEvent.KEYCODE_MOVE_HOME -> {
                finishComposition()
                sendKey(TerminalInput.Key.HOME, event)
                return true
            }
            KeyEvent.KEYCODE_MOVE_END -> {
                finishComposition()
                sendKey(TerminalInput.Key.END, event)
                return true
            }
            KeyEvent.KEYCODE_PAGE_UP -> {
                finishComposition()
                sendKey(TerminalInput.Key.PGUP, event)
                return true
            }
            KeyEvent.KEYCODE_PAGE_DOWN -> {
                finishComposition()
                sendKey(TerminalInput.Key.PGDN, event)
                return true
            }
            KeyEvent.KEYCODE_TAB -> {
                finishComposition()
                sendKey(TerminalInput.Key.TAB, event)
                return true
            }
            KeyEvent.KEYCODE_ESCAPE -> {
                finishComposition()
                sendKey(TerminalInput.Key.ESC, event)
                return true
            }
            KeyEvent.KEYCODE_CTRL_LEFT,
            KeyEvent.KEYCODE_CTRL_RIGHT,
            KeyEvent.KEYCODE_ALT_LEFT,
            KeyEvent.KEYCODE_ALT_RIGHT,
            KeyEvent.KEYCODE_SHIFT_LEFT,
            KeyEvent.KEYCODE_SHIFT_RIGHT -> return true
        }

        val metaWithoutCtrlAlt = event.metaState and
            (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK).inv()
        val unicode = event.getUnicodeChar(metaWithoutCtrlAlt)
        if (unicode != 0) {
            finishComposition()
            sendEncodedText(unicode.toChar().toString(), event)
            return true
        }
        return false
    }

    private fun isHandledKeyCode(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_DEL,
            KeyEvent.KEYCODE_FORWARD_DEL,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MOVE_HOME,
            KeyEvent.KEYCODE_MOVE_END,
            KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent.KEYCODE_PAGE_DOWN,
            KeyEvent.KEYCODE_TAB,
            KeyEvent.KEYCODE_ESCAPE,
            KeyEvent.KEYCODE_CTRL_LEFT,
            KeyEvent.KEYCODE_CTRL_RIGHT,
            KeyEvent.KEYCODE_ALT_LEFT,
            KeyEvent.KEYCODE_ALT_RIGHT,
            KeyEvent.KEYCODE_SHIFT_LEFT,
            KeyEvent.KEYCODE_SHIFT_RIGHT -> true
            else -> {
                if (event == null) return false
                val metaWithoutCtrlAlt = event.metaState and
                    (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK).inv()
                event.getUnicodeChar(metaWithoutCtrlAlt) != 0
            }
        }
    }

    private inner class TerminalInputConnection :
        BaseInputConnection(this@TerminalInputView, true) {

        override fun getEditable(): Editable? = null

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            this@TerminalInputView.commitComposition(text?.toString().orEmpty())
            return true
        }

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            this@TerminalInputView.replaceComposition(text?.toString().orEmpty())
            return true
        }

        override fun finishComposingText(): Boolean {
            this@TerminalInputView.finishComposition()
            return true
        }

        override fun setComposingRegion(start: Int, end: Int): Boolean = true

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            this@TerminalInputView.deleteAround(beforeLength, afterLength, byCodePoints = false)
            return true
        }

        override fun deleteSurroundingTextInCodePoints(
            beforeLength: Int,
            afterLength: Int,
        ): Boolean {
            this@TerminalInputView.deleteAround(beforeLength, afterLength, byCodePoints = true)
            return true
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_UP) {
                return this@TerminalInputView.isHandledKeyCode(event.keyCode, event)
            }
            return this@TerminalInputView.handleKeyEvent(event)
        }

        override fun performEditorAction(actionCode: Int): Boolean {
            this@TerminalInputView.finishComposition()
            this@TerminalInputView.sendEnterKey()
            return true
        }

        override fun getTextBeforeCursor(length: Int, flags: Int): CharSequence? =
            this@TerminalInputView.compositionBeforeCursor(length)

        override fun getTextAfterCursor(length: Int, flags: Int): CharSequence? = ""

        override fun getSelectedText(flags: Int): CharSequence? = null

        override fun getCursorCapsMode(reqModes: Int): Int = 0

        override fun setSelection(start: Int, end: Int): Boolean = true

        override fun closeConnection() {
            this@TerminalInputView.finishComposition()
            super.closeConnection()
        }
    }

    private companion object {
        const val MAX_FOCUS_RETRIES = 12
        const val FOCUS_RETRY_DELAY_MS = 16L
    }
}
