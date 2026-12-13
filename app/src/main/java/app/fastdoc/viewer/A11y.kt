package app.fastdoc.viewer

import android.graphics.Rect
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider

/**
 * Lets TalkBack read a view that draws its own text. The view lists what is on screen as items
 * (a paragraph, a cell, a block of page text) with stable ids and view-relative bounds; TalkBack
 * sees each as a text node it can swipe to, touch to explore, and read aloud.
 *
 * Nothing here runs unless an accessibility service is on.
 */
internal class A11y(
    private val host: View,
    /** The items now on screen, in reading order. */
    private val collect: () -> List<Item>,
    /** Scrolls about a screen; returns false at the end. */
    private val scroll: (forward: Boolean) -> Boolean,
) : AccessibilityNodeProvider() {

    class Item(val id: Int, val text: CharSequence, val bounds: Rect)

    private val manager = host.context.getSystemService(AccessibilityManager::class.java)
    private var items: List<Item> = emptyList()
    private var focused = INVALID
    private var hovered = INVALID
    private val loc = IntArray(2)
    private var changePosted = false

    val active get() = manager.isEnabled

    /** Call when what is on screen changed: scrolled, zoomed, or new content arrived. */
    fun contentChanged() {
        if (!manager.isEnabled || changePosted) return
        changePosted = true
        host.postDelayed({
            changePosted = false
            send(View.NO_ID, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        }, 200)
    }

    /** For View.dispatchHoverEvent: explore by touch. */
    fun hover(e: MotionEvent): Boolean {
        if (!manager.isEnabled || !manager.isTouchExplorationEnabled) return false
        if (items.isEmpty()) items = collect()
        val id = when (e.actionMasked) {
            MotionEvent.ACTION_HOVER_EXIT -> INVALID
            else -> items.firstOrNull { it.bounds.contains(e.x.toInt(), e.y.toInt()) }?.id ?: INVALID
        }
        if (id != hovered) {
            val old = hovered
            hovered = id
            if (id != INVALID) send(id, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER)
            if (old != INVALID) send(old, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
        }
        return id != INVALID
    }

    override fun createAccessibilityNodeInfo(virtualId: Int): AccessibilityNodeInfo? {
        if (virtualId == View.NO_ID) {
            items = collect()
            @Suppress("DEPRECATION")
            val n = AccessibilityNodeInfo.obtain(host)
            host.onInitializeAccessibilityNodeInfo(n)
            for (it in items) n.addChild(host, it.id)
            n.isScrollable = true
            n.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            n.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
            return n
        }
        val item = items.firstOrNull { it.id == virtualId } ?: return null
        @Suppress("DEPRECATION")
        val n = AccessibilityNodeInfo.obtain(host, virtualId)
        n.packageName = host.context.packageName
        n.className = "android.widget.TextView"
        n.setParent(host)
        n.text = item.text
        n.isEnabled = true
        n.isFocusable = true
        host.getLocationOnScreen(loc)
        val r = Rect(item.bounds)
        r.intersect(0, 0, host.width, host.height)
        r.offset(loc[0], loc[1])
        n.setBoundsInScreen(r)
        n.isVisibleToUser = !r.isEmpty
        n.isAccessibilityFocused = focused == virtualId
        n.addAction(
            if (focused == virtualId) AccessibilityNodeInfo.AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS
            else AccessibilityNodeInfo.AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS
        )
        return n
    }

    override fun performAction(virtualId: Int, action: Int, arguments: Bundle?): Boolean {
        if (virtualId == View.NO_ID) {
            return when (action) {
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> scroll(true)
                AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> scroll(false)
                else -> host.performAccessibilityAction(action, arguments)
            }
        }
        return when (action) {
            AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> {
                if (focused == virtualId) return false
                val old = focused
                focused = virtualId
                if (old != INVALID) send(old, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                send(virtualId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
                true
            }
            AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> {
                if (focused != virtualId) return false
                focused = INVALID
                send(virtualId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                true
            }
            else -> false
        }
    }

    private fun send(virtualId: Int, type: Int) {
        // The service may have been turned off since the event was queued; sending then throws.
        if (!manager.isEnabled) return
        val parent = host.parent ?: return
        @Suppress("DEPRECATION")
        val e = AccessibilityEvent.obtain(type)
        e.packageName = host.context.packageName
        if (virtualId == View.NO_ID) {
            host.onInitializeAccessibilityEvent(e)
            if (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) e.contentChangeTypes = AccessibilityEvent.CONTENT_CHANGE_TYPE_SUBTREE
        } else {
            e.className = "android.widget.TextView"
            e.setSource(host, virtualId)
            items.firstOrNull { it.id == virtualId }?.let { e.text.add(it.text) }
        }
        parent.requestSendAccessibilityEvent(host, e)
    }

    private companion object {
        const val INVALID = Int.MIN_VALUE
    }
}
