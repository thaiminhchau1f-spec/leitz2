package com.leitz.voiceai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.KeyEvent
import androidx.core.content.ContextCompat
import android.graphics.Path
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.text.Normalizer
import java.util.Locale

class NhiMyAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: NhiMyAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Passive observer; actions are dispatched on demand via voice commands.
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event != null && event.action == KeyEvent.ACTION_DOWN) {
            if (event.keyCode == KeyEvent.KEYCODE_VOICE_ASSIST ||
                event.keyCode == KeyEvent.KEYCODE_ASSIST ||
                event.keyCode == KeyEvent.KEYCODE_HEADSETHOOK
            ) {
                val svc = Intent(this, VoiceControlService::class.java).apply {
                    action = VoiceControlService.ACTION_LISTEN_NOW
                }
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        ContextCompat.startForegroundService(this, svc)
                    } else {
                        startService(svc)
                    }
                } catch (_: Exception) {
                }
                return true
            }
        }
        return super.onKeyEvent(event)
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    private fun screenMetrics(): Pair<Float, Float> {
        val dm = resources.displayMetrics
        return Pair(dm.widthPixels.toFloat(), dm.heightPixels.toFloat())
    }

    fun swipeUp(): Boolean {
        val (w, h) = screenMetrics()
        val path = Path().apply {
            moveTo(w * 0.5f, h * 0.78f)
            lineTo(w * 0.5f, h * 0.22f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 260L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun swipeDown(): Boolean {
        val (w, h) = screenMetrics()
        val path = Path().apply {
            moveTo(w * 0.5f, h * 0.24f)
            lineTo(w * 0.5f, h * 0.78f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 260L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun swipeLeft(): Boolean {
        val (w, h) = screenMetrics()
        val path = Path().apply {
            moveTo(w * 0.80f, h * 0.5f)
            lineTo(w * 0.20f, h * 0.5f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 250L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun swipeRight(): Boolean {
        val (w, h) = screenMetrics()
        val path = Path().apply {
            moveTo(w * 0.20f, h * 0.5f)
            lineTo(w * 0.80f, h * 0.5f)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 250L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun tapCenter(): Boolean {
        val (w, h) = screenMetrics()
        val path = Path().apply { moveTo(w * 0.5f, h * 0.5f) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 50L)
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun doubleTapCenter(): Boolean {
        val (w, h) = screenMetrics()
        val p1 = Path().apply { moveTo(w * 0.5f, h * 0.5f) }
        val p2 = Path().apply { moveTo(w * 0.5f, h * 0.5f) }
        val builder = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0L, 45L))
            .addStroke(GestureDescription.StrokeDescription(p2, 110L, 45L))
        return dispatchGesture(builder.build(), null, null)
    }

    fun performBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)
    fun performHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun performRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    fun clickByText(rawQuery: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val target = normalizeText(rawQuery)
        if (target.isEmpty()) return false

        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)

        var bestPartial: AccessibilityNodeInfo? = null
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val textNorm = normalizeText(node.text?.toString().orEmpty())
            val descNorm = normalizeText(node.contentDescription?.toString().orEmpty())

            val exactMatch = (textNorm == target && textNorm.isNotEmpty()) ||
                (descNorm == target && descNorm.isNotEmpty())
            val partialMatch = (textNorm.contains(target) && textNorm.isNotEmpty()) ||
                (descNorm.contains(target) && descNorm.isNotEmpty())

            if (exactMatch) {
                if (clickNodeOrParent(node)) return true
            } else if (partialMatch && bestPartial == null) {
                bestPartial = node
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }

        return bestPartial?.let { clickNodeOrParent(it) } ?: false
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur.isClickable) {
                return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            cur = cur.parent
            depth++
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    fun inputTextSmart(text: String): Boolean {
        // Always copy to clipboard as reliable fallback
        try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("NhiMyDictation", text))
        } catch (_: Exception) {
        }

        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val targetNode = if (focused != null && isEditableNode(focused)) {
            focused
        } else {
            findFirstEditableNode(root)
        } ?: return false

        targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return true
        }
        return targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    private fun isEditableNode(node: AccessibilityNodeInfo): Boolean {
        val cls = node.className?.toString().orEmpty()
        return node.isEditable || cls.contains("EditText", ignoreCase = true)
    }

    private fun findFirstEditableNode(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            if (isEditableNode(node) && node.isVisibleToUser) {
                return node
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return null
    }

    fun getVisibleLabels(limit: Int = 20): List<String> {
        val root = rootInActiveWindow ?: return emptyList()
        val labels = LinkedHashSet<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        while (queue.isNotEmpty() && labels.size < limit) {
            val node = queue.removeFirst()
            if (node.isVisibleToUser) {
                val txt = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                if (txt.isNotEmpty() && txt.length <= 32) labels.add(txt)
                else if (desc.isNotEmpty() && desc.length <= 32) labels.add(desc)
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { queue.add(it) }
            }
        }
        return labels.toList()
    }

    private fun normalizeText(input: String): String {
        val lower = input.lowercase(Locale("vi", "VN")).replace("đ", "d")
        val decomposed = Normalizer.normalize(lower, Normalizer.Form.NFD)
        return decomposed.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "").trim()
    }
}
