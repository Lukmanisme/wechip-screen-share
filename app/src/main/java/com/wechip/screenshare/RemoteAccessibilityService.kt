package com.wechip.screenshare

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Point
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.max
import kotlin.math.min

class RemoteAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: RemoteAccessibilityService? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var gestureBusy = false
    private var lastX = 0f
    private var lastY = 0f
    private var pendingX: Float? = null
    private var pendingY: Float? = null
    private var pendingUp = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        ShareStateBus.notifyAccessChanged(true)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        ShareStateBus.notifyAccessChanged(false)
        super.onDestroy()
    }

    fun getScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            @Suppress("DEPRECATION")
            val display = wm.defaultDisplay
            val pt = Point()
            @Suppress("DEPRECATION")
            display.getRealSize(pt)
            pt.x to pt.y
        }
    }

    fun handleTouch(action: String, normX: Double, normY: Double) {
        mainHandler.post {
            val (w, h) = getScreenSize()
            val px = (normX.coerceIn(0.0, 1.0) * (w - 1)).toFloat()
            val py = (normY.coerceIn(0.0, 1.0) * (h - 1)).toFloat()

            when (action) {
                "down" -> {
                    activeStroke = null
                    gestureBusy = false
                    pendingX = null
                    pendingY = null
                    pendingUp = false
                    lastX = px
                    lastY = py

                    val path = Path().apply { moveTo(px, py) }
                    val stroke = GestureDescription.StrokeDescription(path, 0, 20, true)
                    dispatchStroke(stroke, px, py)
                }
                "move" -> {
                    if (activeStroke == null && !gestureBusy) return@post
                    if (gestureBusy) {
                        pendingX = px
                        pendingY = py
                    } else {
                        continueActiveStroke(px, py, willContinue = true)
                    }
                }
                "up" -> {
                    if (activeStroke == null && !gestureBusy) return@post
                    if (gestureBusy) {
                        pendingX = px
                        pendingY = py
                        pendingUp = true
                    } else {
                        continueActiveStroke(px, py, willContinue = false)
                    }
                }
            }
        }
    }

    private fun dispatchStroke(
        stroke: GestureDescription.StrokeDescription,
        targetX: Float,
        targetY: Float
    ) {
        gestureBusy = true
        activeStroke = stroke
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val accepted = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    gestureBusy = false
                    lastX = targetX
                    lastY = targetY
                    flushPendingStroke()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    gestureBusy = false
                    activeStroke = null
                    pendingX = null
                    pendingY = null
                    pendingUp = false
                }
            },
            mainHandler
        )
        if (!accepted) {
            gestureBusy = false
            activeStroke = null
        }
    }

    private fun continueActiveStroke(targetX: Float, targetY: Float, willContinue: Boolean) {
        val current = activeStroke ?: return
        val path = Path().apply {
            moveTo(lastX, lastY)
            lineTo(targetX, targetY)
        }
        val next = current.continueStroke(path, 0, 16, willContinue)
        if (willContinue) {
            dispatchStroke(next, targetX, targetY)
        } else {
            activeStroke = null
            gestureBusy = false
            pendingX = null
            pendingY = null
            pendingUp = false
            dispatchGesture(GestureDescription.Builder().addStroke(next).build(), null, mainHandler)
        }
    }

    private fun flushPendingStroke() {
        val nx = pendingX
        val ny = pendingY
        val isUp = pendingUp
        pendingX = null
        pendingY = null
        pendingUp = false

        if (isUp) {
            continueActiveStroke(nx ?: lastX, ny ?: lastY, willContinue = false)
        } else if (nx != null && ny != null) {
            continueActiveStroke(nx, ny, willContinue = true)
        }
    }

    fun handleScroll(normX: Double, normY: Double, dx: Int, dy: Int) {
        mainHandler.post {
            val (w, h) = getScreenSize()
            val startX = (normX.coerceIn(0.05, 0.95) * w).toFloat()
            val startY = (normY.coerceIn(0.05, 0.95) * h).toFloat()
            val deltaY = when {
                dy > 0 -> -h * 0.18f
                dy < 0 -> h * 0.18f
                else -> 0f
            }
            val deltaX = when {
                dx > 0 -> -w * 0.15f
                dx < 0 -> w * 0.15f
                else -> 0f
            }
            val endX = min(w - 10f, max(10f, startX + deltaX))
            val endY = min(h - 10f, max(10f, startY + deltaY))
            val path = Path().apply {
                moveTo(startX, startY)
                lineTo(endX, endY)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0, 180)
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, mainHandler)
        }
    }

    fun handleKey(code: String) {
        mainHandler.post {
            when (code) {
                "BACK" -> performGlobalAction(GLOBAL_ACTION_BACK)
                "HOME" -> performGlobalAction(GLOBAL_ACTION_HOME)
                "RECENTS" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
                "POWER" -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                    } else {
                        performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
                    }
                }
                "VOL_UP" -> adjustVolume(AudioManager.ADJUST_RAISE)
                "VOL_DOWN" -> adjustVolume(AudioManager.ADJUST_LOWER)
                "BACKSPACE" -> deleteLastChar()
                "ENTER" -> performEnterAction()
                "TAB" -> findFocusedEditable()?.performAction(AccessibilityNodeInfo.ACTION_NEXT_HTML_ELEMENT)
            }
        }
    }

    private fun adjustVolume(direction: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
    }

    fun handleText(text: String) {
        if (text.isEmpty()) return
        mainHandler.post {
            val node = findFocusedEditable() ?: return@post
            val current = getEditableText(node)
            val selStart = node.textSelectionStart.coerceIn(0, current.length)
            val selEnd = node.textSelectionEnd.coerceIn(selStart, current.length)
            val updated = StringBuilder(current).replace(selStart, selEnd, text).toString()

            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

            val cursorPos = selStart + text.length
            val selArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursorPos)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursorPos)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
        }
    }

    private fun deleteLastChar() {
        val node = findFocusedEditable() ?: return
        val current = getEditableText(node)
        if (current.isEmpty()) return
        val selStart = node.textSelectionStart.coerceIn(0, current.length)
        val selEnd = node.textSelectionEnd.coerceIn(selStart, current.length)
        val (newText, newCursor) = if (selEnd > selStart) {
            current.removeRange(selStart, selEnd) to selStart
        } else if (selStart > 0) {
            current.removeRange(selStart - 1, selStart) to (selStart - 1)
        } else {
            return
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newText)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        val selArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, newCursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, newCursor)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
    }

    private fun performEnterAction() {
        val node = findFocusedEditable() ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                return
            }
        }
        handleText("\n")
    }

    fun setClipboard(text: String, pasteNow: Boolean) {
        mainHandler.post {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("WeCHIP", text))
            if (pasteNow) {
                findFocusedEditable()?.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
        }
    }

    fun readClipboard(): String {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip ?: return ""
        return if (clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(this)?.toString() ?: ""
        } else {
            ""
        }
    }

    private fun getEditableText(node: AccessibilityNodeInfo): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText) {
            return ""
        }
        return node.text?.toString() ?: ""
    }

    private fun findFocusedEditable(): AccessibilityNodeInfo? {
        val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            return focused
        }
        val root = rootInActiveWindow ?: return null
        return findEditableRecursive(root)
    }

    private fun findEditableRecursive(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isFocused) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val match = findEditableRecursive(child)
            if (match != null) return match
        }
        return null
    }
}
