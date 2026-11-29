package com.alto.ai.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

class AltoAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        instance = null
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun dumpScreenToCompactJson(): String {
        val root = rootInActiveWindow ?: return "[]"
        val nodesArray = JSONArray()
        collectInteractiveNodes(root, nodesArray, 0)
        return nodesArray.toString()
    }

    private fun collectInteractiveNodes(node: AccessibilityNodeInfo?, out: JSONArray, depth: Int) {
        if (node == null || out.length() >= 60) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val id = node.viewIdResourceName?.substringAfterLast("/")?.trim().orEmpty()

        if (node.isClickable || node.isEditable || text.isNotEmpty() || desc.isNotEmpty()) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            val obj = JSONObject().apply {
                if (text.isNotEmpty()) put("text", text.take(40))
                if (desc.isNotEmpty()) put("desc", desc.take(40))
                if (id.isNotEmpty()) put("id", id)
                put("click", node.isClickable)
                put("edit", node.isEditable)
                put("bounds", "${rect.centerX()},${rect.centerY()}")
            }
            out.put(obj)
        }

        for (i in 0 until node.childCount) {
            collectInteractiveNodes(node.getChild(i), out, depth + 1)
        }
    }

    fun clickByTarget(target: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = findNode(root, target)
        if (node != null) {
            var clickable: AccessibilityNodeInfo? = node
            while (clickable != null && !clickable.isClickable) {
                clickable = clickable.parent
            }
            if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            val rect = Rect()
            node.getBoundsInScreen(rect)
            return tapCoordinates(rect.centerX().toFloat(), rect.centerY().toFloat())
        }
        return false
    }

    fun typeIntoTarget(target: String?, textToType: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val node = if (!target.isNullOrBlank()) {
            findNode(root, target) ?: findFirstEditable(root)
        } else {
            findFirstEditable(root)
        } ?: return false

        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToType)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun tapCoordinates(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    suspend fun swipe(startX: Float, startY: Float, endX: Float, endY: Float, durationMs: Long = 350L): Boolean =
        suspendCoroutine { cont ->
            val path = Path().apply {
                moveTo(startX, startY)
                lineTo(endX, endY)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
                .build()
            val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) = cont.resume(true)
                override fun onCancelled(gestureDescription: GestureDescription?) = cont.resume(false)
            }, null)
            if (!dispatched) cont.resume(false)
        }

    fun performSystemGlobal(action: Int): Boolean = performGlobalAction(action)

    private fun findNode(node: AccessibilityNodeInfo?, target: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        val id = node.viewIdResourceName.orEmpty()

        if (text.equals(target, ignoreCase = true) ||
            desc.equals(target, ignoreCase = true) ||
            id.endsWith(target, ignoreCase = true) ||
            text.contains(target, ignoreCase = true) ||
            desc.contains(target, ignoreCase = true)
        ) {
            return node
        }

        for (i in 0 until node.childCount) {
            val found = findNode(node.getChild(i), target)
            if (found != null) return found
        }
        return null
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    companion object {
        @Volatile
        var instance: AltoAccessibilityService? = null
    }
}
