package com.myai.app

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

// When MyAI opens a WhatsApp chat with a ready message, this taps the Send button.
// It only acts for a short time after MyAI asks for it (armUntil), never on its own.
class WhatsAppSendService : AccessibilityService() {

    companion object {
        @Volatile
        var armUntil: Long = 0L
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (System.currentTimeMillis() > armUntil) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg != "com.whatsapp" && pkg != "com.whatsapp.w4b") return

        val root = rootInActiveWindow ?: return
        val send = findSend(root)
        if (send != null) {
            armUntil = 0L
            send.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    private fun findSend(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val byId = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/send")
        if (!byId.isNullOrEmpty()) return byId[0]
        return findByDescription(root)
    }

    private fun findByDescription(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val d = node.contentDescription?.toString()
        if (d != null && d.equals("Send", ignoreCase = true) && node.isClickable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findByDescription(child)
            if (found != null) return found
        }
        return null
    }

    override fun onInterrupt() {}
}
