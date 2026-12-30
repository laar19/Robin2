package com.robin.app.speech.accessibility

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

data class InjectionResult(
    val text: String,
    val cursorPosition: Int
)

/**
 * AccessibilityService that enables direct text injection into any currently focused
 * editable view across the Android OS.
 */
class VoiceAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "VoiceAccessibility"
        @Volatile
        private var instance: VoiceAccessibilityService? = null

        @Volatile
        internal var passwordCheckOverride: (() -> Boolean)? = null

        /**
         * Returns true if the service is currently enabled and connected.
         */
        fun isServiceRunning(): Boolean = instance != null

        /**
         * Returns true if the currently focused input node is marked as a password field.
         */
        fun isFocusedNodePassword(): Boolean {
            passwordCheckOverride?.let { return it() }
            val service = instance ?: return false
            return service.checkFocusedNodePassword()
        }

        /**
         * Injects the specified text into the currently active editable input field.
         */
        fun injectTextIntoFocusedView(text: String): Boolean {
            val service = instance
            if (service == null) {
                Log.w(TAG, "VoiceAccessibilityService is not connected")
                return false
            }
            return service.performInjection(text)
        }

        /**
         * Pure helper that calculates resulting text and cursor position for text injection.
         * Treats the field as empty when [isShowingHintText] is true or [rawText] matches [hintText].
         * Inserts at cursor or replaces selection when bounds are valid; otherwise appends at the end.
         */
        internal fun computeInjectionResult(
            rawText: CharSequence?,
            hintText: CharSequence?,
            isShowingHintText: Boolean,
            selectionStart: Int,
            selectionEnd: Int,
            dictatedText: String
        ): InjectionResult {
            val raw = rawText?.toString() ?: ""
            val hint = hintText?.toString()
            val isEmptyDueToHint = isShowingHintText || (!hint.isNullOrEmpty() && raw == hint)
            val existingText = if (isEmptyDueToHint) "" else raw

            val len = existingText.length
            val hasValidSelection = !isEmptyDueToHint &&
                selectionStart >= 0 &&
                selectionEnd >= 0 &&
                selectionStart <= len &&
                selectionEnd <= len

            return if (hasValidSelection) {
                val start = minOf(selectionStart, selectionEnd)
                val end = maxOf(selectionStart, selectionEnd)
                val before = existingText.substring(0, start)
                val after = existingText.substring(end)
                val leadingSpace = if (before.isNotEmpty() && !before.endsWith(" ") && !before.endsWith("\n")) " " else ""
                val trailingSpace = if (after.isNotEmpty() && !after.startsWith(" ") && !after.startsWith("\n") && !dictatedText.endsWith(" ")) " " else ""
                val inserted = leadingSpace + dictatedText
                val newText = before + inserted + trailingSpace + after
                InjectionResult(
                    text = newText,
                    cursorPosition = before.length + inserted.length
                )
            } else {
                val prefix = if (existingText.isNotEmpty() && !existingText.endsWith(" ") && !existingText.endsWith("\n")) " " else ""
                val newText = existingText + prefix + dictatedText
                InjectionResult(
                    text = newText,
                    cursorPosition = newText.length
                )
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.d(TAG, "VoiceAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Monitored for window/focus changes if needed
    }

    override fun onInterrupt() {
        Log.w(TAG, "VoiceAccessibilityService interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance == this) {
            instance = null
        }
        Log.d(TAG, "VoiceAccessibilityService destroyed")
    }

    private fun checkFocusedNodePassword(): Boolean {
        val root = rootInActiveWindow ?: return false
        var targetNode: AccessibilityNodeInfo? = null
        return try {
            targetNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: findEditableNode(root)
            targetNode?.isPassword == true
        } catch (e: Exception) {
            Log.w(TAG, "Error checking focused node sensitivity", e)
            false
        } finally {
            if (targetNode != null && targetNode != root) {
                try {
                    targetNode.recycle()
                } catch (_: Exception) {}
            }
        }
    }

    private fun performInjection(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        var targetNode: AccessibilityNodeInfo? = null
        try {
            // Attempt 1: Standard input focus search
            targetNode = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

            // Attempt 2: If standard focus not found, search recursively for an editable or focused node
            if (targetNode == null) {
                targetNode = findEditableNode(root)
            }

            if (targetNode != null && targetNode.isEditable) {
                val hintText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) targetNode.hintText else null
                val isShowingHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) targetNode.isShowingHintText else false
                val result = computeInjectionResult(
                    rawText = targetNode.text,
                    hintText = hintText,
                    isShowingHintText = isShowingHint,
                    selectionStart = targetNode.textSelectionStart,
                    selectionEnd = targetNode.textSelectionEnd,
                    dictatedText = text
                )

                val bundle = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, result.text)
                }

                val success = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
                if (success) {
                    val selectionBundle = Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, result.cursorPosition)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, result.cursorPosition)
                    }
                    targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectionBundle)
                }
                Log.d(TAG, "Injected text successfully: $success")
                return success
            } else {
                Log.w(TAG, "No editable focused node found to inject text")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error performing text injection", e)
        } finally {
            if (targetNode != null && targetNode != root) {
                try {
                    targetNode.recycle()
                } catch (_: Exception) {}
            }
        }
        return false
    }

    private fun findEditableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isFocused && node.isEditable) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findEditableNode(child)
            if (found != null) {
                return found
            }
            child.recycle()
        }
        return null
    }
}
