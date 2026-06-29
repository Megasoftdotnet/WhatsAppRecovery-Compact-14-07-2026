package com.example.whatsapprecovery

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class WhatsAppAccessibilityService : AccessibilityService() {

    private val TAG = "AccessibilityService"

    private val heartbeatHandler = Handler(Looper.getMainLooper())

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            updateHeartbeat()
            Log.d(TAG, "Accessibility heartbeat updated by timer")
            heartbeatHandler.postDelayed(this, 60_000)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()

        Log.d(TAG, "Accessibility Service Connected")

        updateHeartbeat()

        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        heartbeatHandler.post(heartbeatRunnable)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        updateHeartbeat()

        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            Log.d("BugTracker", "Accessibility Heartbeat: Window changed")
        }

        if (event == null) return

        val packageName = event.packageName?.toString()
        if (packageName != "com.whatsapp" && packageName != "com.whatsapp.w4b") return

        val rootNode = rootInActiveWindow ?: return

        val chatName = findChatName(rootNode, packageName)

        if (chatName != null && chatName != "WhatsApp" && chatName != "WhatsApp Business") {
            val messageCountSuffix = Regex(
                pattern = """\s*\(\s*\p{Nd}+\s+(?:messages?|رسائل|رسالة)[^)]*\)\s*""",
                option = RegexOption.IGNORE_CASE
            )

            val cleanChatName = chatName
                .replace(messageCountSuffix, "")
                .trim()

            ActiveChatTracker.currentChatName = cleanChatName

            Log.d("BugTracker", "Screen Reader sees open chat with: $cleanChatName")
        } else {
            ActiveChatTracker.currentChatName = null
            Log.d("BugTracker", "Screen Reader failed or chat closed. Current value is null")
        }
    }

    private fun findChatName(
        rootNode: AccessibilityNodeInfo,
        pkg: String
    ): String? {
        val commonIds = listOf(
            "$pkg:id/conversation_contact_name",
            "$pkg:id/conversation_contact_name_text",
            "$pkg:id/contact_name",
            "$pkg:id/title",
            "$pkg:id/toolbar"
        )

        for (id in commonIds) {
            val nodes = rootNode.findAccessibilityNodeInfosByViewId(id)
            if (!nodes.isNullOrEmpty()) {
                for (node in nodes) {
                    val text = node.text?.toString()?.trim()
                    if (!text.isNullOrBlank() &&
                        text != "WhatsApp" &&
                        text != "WhatsApp Business"
                    ) {
                        return text
                    }
                }
            }
        }

        return scanForHeaderName(rootNode)
    }

    private fun scanForHeaderName(node: AccessibilityNodeInfo?): String? {
        if (node == null) return null

        val text = node.text?.toString()?.trim()

        if (!text.isNullOrBlank() &&
            text != "WhatsApp" &&
            text != "WhatsApp Business"
        ) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)

            if (bounds.top in 0..300 && bounds.left < 700) {
                return text
            }
        }

        for (i in 0 until node.childCount) {
            val result = scanForHeaderName(node.getChild(i))
            if (result != null) return result
        }

        return null
    }

    override fun onInterrupt() {
        Log.e(TAG, "Service Interrupted")
    }

    override fun onDestroy() {
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        updateHeartbeat()
        Log.e(TAG, "Accessibility Service Destroyed")
        super.onDestroy()
    }

    private fun updateHeartbeat() {
        val prefs = getSharedPreferences(
            "ServiceHealth",
            MODE_PRIVATE
        )

        prefs.edit()
            .putLong(
                "last_accessibility_heartbeat",
                System.currentTimeMillis()
            )
            .apply()
    }
}