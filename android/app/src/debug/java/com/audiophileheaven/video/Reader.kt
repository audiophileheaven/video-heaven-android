// SPDX-License-Identifier: GPL-3.0-or-later
package com.audiophileheaven.video

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * What a screen reader finds on the screen, in the order it goes through it, for emulators whose image has no TalkBack. It
 * turns touch exploration on, as TalkBack does. By broadcast: `ahv.read` lists; `ahv.do --es name X --es act click|forward|
 * backward|<a custom action's name>` acts without a touch; what would be said by itself is logged as it comes ("says").
 */
class Reader : AccessibilityService() {
    private val told = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                "ahv.read" -> list().forEachIndexed { n, s -> Log.i(TAG, "${n + 1}. ${line(s)}") }.also { Log.i(TAG, "end") }
                "ahv.do" -> Log.i(TAG, "did ${i.getStringExtra("name")}: ${act(i.getStringExtra("name").orEmpty(), i.getStringExtra("act") ?: "click")}")
            }
        }
    }

    override fun onServiceConnected() {
        registerReceiver(told, IntentFilter().apply { addAction("ahv.read"); addAction("ahv.do") }, if (android.os.Build.VERSION.SDK_INT >= 33) RECEIVER_EXPORTED else 0)
        Log.i(TAG, "here")
    }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        val what = when {
            e.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "pane"
            e.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT -> "announcement"
            e.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && e.contentChangeTypes and (AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_TITLE or AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED) != 0 -> "pane"
            e.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && e.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_STATE_DESCRIPTION != 0 -> "state"
            e.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED && (e.source?.liveRegion ?: 0) != 0 -> "live"
            else -> return
        }
        Log.i(TAG, "says ($what) ${e.text.joinToString(" ")}|${e.source?.let { name(it) }.orEmpty()}|${if (android.os.Build.VERSION.SDK_INT >= 30) e.source?.stateDescription ?: "" else ""}")
    }

    override fun onInterrupt() = Unit

    private fun list(): List<AccessibilityNodeInfo> {
        val all = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || !n.isVisibleToUser) return
            all += n
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(rootInActiveWindow)
        // Compose says for each thing which one comes before it; the children's own order is only the way they are drawn
        val next = HashMap<AccessibilityNodeInfo, AccessibilityNodeInfo>()
        for (n in all) n.traversalBefore?.let { next[n] = it }
        val order = LinkedHashSet<AccessibilityNodeInfo>()
        for (n in all.filter { it !in next.values }) {
            var at: AccessibilityNodeInfo? = n
            while (at != null && order.add(at)) at = next[at]
        }
        order += all
        return order.filter(::stops)
    }

    private fun touchable(n: AccessibilityNodeInfo) = n.isClickable || n.isLongClickable || n.isFocusable && n.rangeInfo != null || n.rangeInfo != null || n.isCheckable
    private fun says(n: AccessibilityNodeInfo) = !n.text.isNullOrBlank() || !n.contentDescription.isNullOrBlank()

    /** A reader rests on what can be used, and on words that belong to nothing that can. */
    private fun stops(n: AccessibilityNodeInfo): Boolean {
        if (touchable(n)) return true
        if (!says(n)) return false
        var p = n.parent
        while (p != null) {
            if (touchable(p) && p.contentDescription != "Video") return false
            p = p.parent
        }
        return true
    }

    private fun name(n: AccessibilityNodeInfo): String {
        n.contentDescription?.takeIf { it.isNotBlank() }?.let { return it.toString() }
        val own = n.text?.takeIf { it.isNotBlank() }?.toString()
        return listOfNotNull(own).plus((0 until n.childCount).mapNotNull { n.getChild(it) }.filter { !touchable(it) }.map(::name).filter { it.isNotEmpty() }).joinToString(", ")
    }

    private fun line(n: AccessibilityNodeInfo): String {
        val r = Rect().also(n::getBoundsInScreen)
        val d = resources.displayMetrics.density
        val role = n.extras.getCharSequence("AccessibilityNodeInfo.roleDescription") ?: n.className?.toString()?.substringAfterLast('.')
        val more = listOfNotNull(
            if (android.os.Build.VERSION.SDK_INT >= 30) n.stateDescription?.let { "state \"$it\"" } else null, if (n.isHeading) "heading" else null, if (n.isSelected) "selected" else null, if (!n.isEnabled) "off" else null,
            n.rangeInfo?.let { "range %.2f".format(it.current) }, n.actionList.filter { it.label != null }.joinToString(", ") { "\"${it.label}\"" }.takeIf { it.isNotEmpty() }?.let { "actions $it" },
            if (r.width() / d < 47.5f || r.height() / d < 47.5f) "${(r.width() / d).toInt()}x${(r.height() / d).toInt()}dp" else null,
        )
        return "[${name(n)}] $role ${more.joinToString("; ")} @${r.left},${r.top}"
    }

    private fun act(name: String, what: String): String {
        // (as a reader does at a list's end: the list itself scrolls on)
        if (what == "scroll") {
            fun find(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? = if (n == null) null else (0 until n.childCount).firstNotNullOfOrNull { find(n.getChild(it)) } ?: n.takeIf { it.isScrollable && it.isVisibleToUser }
            return "scrolled: ${find(rootInActiveWindow)?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)}"
        }
        val n = list().firstOrNull { name(it) == name } ?: list().firstOrNull { name(it).contains(name, true) } ?: return "not found"
        val id = when (what) {
            "click" -> AccessibilityNodeInfo.ACTION_CLICK
            "forward" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            "backward" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            "focus" -> AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS
            else -> n.actionList.firstOrNull { it.label == what }?.id ?: return "no action $what"
        }
        return "${n.performAction(id, Bundle())} on [${name(n)}]"
    }

    private companion object {
        const val TAG = "ahv-reader"
    }
}
