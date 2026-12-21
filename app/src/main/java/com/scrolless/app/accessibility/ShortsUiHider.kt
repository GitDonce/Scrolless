/*
 * Copyright (C) 2026 Scrolless
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.scrolless.app.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.ContentValues
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.RequiresApi
import com.scrolless.app.ui.overlay.ContentCoverTarget
import com.scrolless.app.ui.overlay.WindowAttachedContentOverlay
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import timber.log.Timber

/**
 * Hides the ways into YouTube Shorts inside the YouTube app itself:
 * - covers the Shorts tab in the bottom bar with a patch in the bar's colour that swallows taps,
 * - covers Shorts shelves and Shorts thumbnails in feeds and search with a "Shorts hidden" patch.
 *
 * Covers are attached to YouTube's window (Android 14+), so they leave with it on Home/Recents.
 * Opening a Short anyway is still handled by the normal Block All bounce.
 *
 * In debug builds it also shows a small "dump" button on YouTube that saves YouTube's
 * accessibility tree to Downloads, used to tune the matchers below for a given phone.
 */
@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
internal class ShortsUiHider(private val service: AccessibilityService, private val showDumpButton: Boolean) {

    private enum class Kind { TAB, FEED, DUMP }

    private data class Target(val kind: Kind, val bounds: ContentBounds)

    private class Shown(val kind: Kind, val overlay: WindowAttachedContentOverlay, var target: ContentCoverTarget.Window)

    private val handler = Handler(Looper.getMainLooper())
    private val shown = mutableListOf<Shown>()
    private var lastRunAt = 0L
    private var pending = false
    private var refreshPending = false
    private val runPending = Runnable {
        pending = false
        update()
    }

    /** Call for every accessibility event; work is coalesced so fast scrolling doesn't flood it. */
    fun onEvent(event: AccessibilityEvent) {
        val fromYouTube = event.packageName?.toString() in YOUTUBE_PACKAGES
        if (fromYouTube && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // A new activity or a return from Recents can give the window a new surface.
            refreshPending = true
        }
        if (!fromYouTube && shown.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        val wait = MIN_INTERVAL_MS - (now - lastRunAt)
        if (wait <= 0) {
            handler.removeCallbacks(runPending)
            pending = false
            update()
        } else if (!pending) {
            pending = true
            handler.postDelayed(runPending, wait)
        }
    }

    fun hideAll() {
        handler.removeCallbacks(runPending)
        pending = false
        shown.forEach { runCatching { it.overlay.hide() } }
        shown.clear()
    }

    private fun update() {
        lastRunAt = SystemClock.uptimeMillis()
        try {
            val window = findYouTubeWindow()
            val root = window?.root
            if (window == null || root == null) {
                hideAll()
                return
            }
            val windowBounds = Rect().also(window::getBoundsInScreen)
            val targets = findTargets(root, windowBounds.width(), windowBounds.height()).toMutableList()
            if (showDumpButton) targets += dumpButtonTarget(windowBounds)
            val refresh = refreshPending
            refreshPending = false
            show(window, targets, refresh)
        } catch (error: RuntimeException) {
            Timber.e(error, "ShortsUiHider update failed")
            hideAll()
        }
    }

    private fun findYouTubeWindow(): AccessibilityWindowInfo? = service.windows.firstOrNull { window ->
        window.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
            window.root?.packageName?.toString() in YOUTUBE_PACKAGES
    }

    private fun show(window: AccessibilityWindowInfo, targets: List<Target>, refresh: Boolean) {
        // Kinds use different views, so keep one list per kind and reuse overlays by position.
        val wanted = targets.groupBy { it.kind }
        val keep = mutableListOf<Shown>()
        for (kind in Kind.entries) {
            val existing = shown.filter { it.kind == kind }
            val next = wanted[kind].orEmpty()
            next.forEachIndexed { index, target ->
                val windowTarget = ContentCoverTarget.Window(window.id, window.displayId, target.bounds)
                val current = existing.getOrNull(index)
                if (current != null) {
                    if (current.target != windowTarget || refresh) {
                        if (current.overlay.show(windowTarget, current.target, refresh)) {
                            current.target = windowTarget
                            keep += current
                        }
                    } else {
                        keep += current
                    }
                } else {
                    val overlay = WindowAttachedContentOverlay(service) { createView(it, kind) }
                    if (overlay.show(windowTarget, null, true)) keep += Shown(kind, overlay, windowTarget)
                }
            }
            existing.drop(next.size).forEach { runCatching { it.overlay.hide() } }
        }
        shown.clear()
        shown += keep
    }

    // ---- Matching -----------------------------------------------------------------------------

    private fun findTargets(root: AccessibilityNodeInfo, width: Int, height: Int): List<Target> {
        val bottomZone = (height * BOTTOM_BAR_ZONE).toInt()
        val found = mutableListOf<Target>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var scanned = 0
        while (queue.isNotEmpty() && scanned < MAX_NODES) {
            val node = queue.removeFirst()
            scanned++
            classify(node, width, height, bottomZone)?.let(found::add)
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
        }
        return dropContained(found)
    }

    private fun classify(node: AccessibilityNodeInfo, width: Int, height: Int, bottomZone: Int): Target? {
        if (!node.isVisibleToUser) return null
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val text = node.text?.toString()?.trim().orEmpty()
        val id = node.viewIdResourceName?.substringAfter(":id/")?.lowercase().orEmpty()

        val isShortsLabel = SHORTS_LABELS.any { desc.equals(it, true) || text.equals(it, true) }
        val isShortsItem = SHORTS_ITEM_HINTS.any { desc.contains(it, true) }
        val isShortsContainer = SHORTS_CONTAINER_IDS.any { it in id }
        if (!isShortsLabel && !isShortsItem && !isShortsContainer) return null

        val bounds = node.windowBounds()
        if (!bounds.isVisible) return null

        if (isShortsLabel && bounds.bottom >= height - bottomZone && bounds.height <= bottomZone) {
            // Bottom bar tab: grow to the tappable tab, but never past the bar itself.
            val tab = node.clickableAncestor { it.height <= bottomZone && it.width <= width / 2 } ?: bounds
            return Target(Kind.TAB, tab)
        }
        if (isShortsContainer) return Target(Kind.FEED, bounds)
        // Shelf header or Shorts thumbnail: cover the tappable card around it, within reason.
        val card = node.clickableAncestor { it.height <= height / 2 } ?: bounds
        return Target(Kind.FEED, card)
    }

    private fun AccessibilityNodeInfo.windowBounds(): ContentBounds {
        val rect = Rect().also(::getBoundsInWindow)
        return ContentBounds(rect.left, rect.top, rect.right, rect.bottom)
    }

    /** This node if clickable, else the nearest clickable parent (up to 3 levels) that [fits]. */
    private fun AccessibilityNodeInfo.clickableAncestor(fits: (ContentBounds) -> Boolean): ContentBounds? {
        var node: AccessibilityNodeInfo? = this
        repeat(4) {
            val current = node ?: return null
            if (current.isClickable) {
                val bounds = current.windowBounds()
                return bounds.takeIf { it.isVisible && fits(it) }
            }
            node = current.parent
        }
        return null
    }

    private fun dropContained(targets: List<Target>): List<Target> = targets.distinct().filter { target ->
        targets.none { other -> other != target && other.kind == target.kind && other.bounds.contains(target.bounds) }
    }

    private fun ContentBounds.contains(other: ContentBounds): Boolean =
        left <= other.left && top <= other.top && right >= other.right && bottom >= other.bottom

    // ---- Views --------------------------------------------------------------------------------

    private fun isDark(context: Context): Boolean =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    private fun createView(context: Context, kind: Kind): View = when (kind) {
        // Same colour as YouTube's bottom bar, so the tab simply looks gone.
        Kind.TAB -> View(context).apply {
            setBackgroundColor(if (isDark(context)) YT_DARK_BG else YT_LIGHT_BG)
            isClickable = true
        }

        Kind.FEED -> FrameLayout(context).apply {
            val dark = isDark(context)
            setBackgroundColor(if (dark) FEED_DARK_BG else FEED_LIGHT_BG)
            isClickable = true
            addView(
                TextView(context).apply {
                    text = "Shorts hidden"
                    textSize = 13f
                    setTextColor(if (dark) Color.LTGRAY else Color.DKGRAY)
                    gravity = Gravity.CENTER
                },
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
            )
        }

        Kind.DUMP -> TextView(context).apply {
            text = "dump"
            textSize = 11f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xCCD32F2F.toInt())
            }
            setOnClickListener { dumpYouTube() }
        }
    }

    private fun dumpButtonTarget(windowBounds: Rect): Target {
        val size = (48 * service.resources.displayMetrics.density).toInt()
        val top = (windowBounds.height() * 0.4f).toInt()
        return Target(Kind.DUMP, ContentBounds(0, top, size, top + size))
    }

    // ---- Inspector ----------------------------------------------------------------------------

    private fun dumpYouTube() {
        try {
            val out = StringBuilder()
            out.appendLine("Scrolless YouTube dump ${Date()}")
            out.appendLine("android=${Build.VERSION.SDK_INT} device=${Build.MANUFACTURER} ${Build.MODEL} locale=${Locale.getDefault()}")
            out.appendLine("dark=${isDark(service)} covers=${shown.joinToString { "${it.kind}${it.target.bounds}" }}")
            service.windows.forEach { window ->
                val root = window.root ?: return@forEach
                val pkg = root.packageName?.toString()
                if (pkg !in YOUTUBE_PACKAGES) return@forEach
                val wb = Rect().also(window::getBoundsInScreen)
                out.appendLine()
                out.appendLine("=== window id=${window.id} type=${window.type} title=${window.title} bounds=$wb")
                dumpNode(root, 0, out)
            }
            val name = "scrolless-dump-" + SimpleDateFormat("HHmmss", Locale.US).format(Date()) + ".txt"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = service.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Could not create $name")
            service.contentResolver.openOutputStream(uri)?.use { it.write(out.toString().toByteArray()) }
            Toast.makeText(service, "Saved $name to Downloads", Toast.LENGTH_LONG).show()
        } catch (error: Exception) {
            Timber.e(error, "Dump failed")
            Toast.makeText(service, "Dump failed: ${error.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun dumpNode(node: AccessibilityNodeInfo, depth: Int, out: StringBuilder) {
        if (depth > 60) return
        val screen = Rect().also(node::getBoundsInScreen)
        out.append("  ".repeat(depth))
        out.append(node.className?.toString()?.substringAfterLast('.'))
        node.viewIdResourceName?.let { out.append(" id=").append(it.substringAfter(":id/")) }
        node.text?.let { out.append(" text=\"").append(it.toString().replace('\n', ' ').take(80)).append('"') }
        node.contentDescription?.let { out.append(" desc=\"").append(it.toString().replace('\n', ' ').take(120)).append('"') }
        out.append(" ").append(screen.toShortString())
        if (node.isClickable) out.append(" clickable")
        if (node.isScrollable) out.append(" scrollable")
        if (!node.isVisibleToUser) out.append(" hidden")
        out.appendLine()
        for (i in 0 until node.childCount) node.getChild(i)?.let { dumpNode(it, depth + 1, out) }
    }

    private companion object {
        val YOUTUBE_PACKAGES = setOf("com.google.android.youtube")

        /** Exact label of the Shorts tab and Shorts shelf header. "Shorts" is not translated in most languages. */
        val SHORTS_LABELS = listOf("Shorts")

        /** Text inside a Shorts thumbnail's description. To be confirmed with a dump. */
        val SHORTS_ITEM_HINTS = listOf("play short")

        /** View id fragments of Shorts shelves. To be confirmed with a dump. */
        val SHORTS_CONTAINER_IDS = listOf("reel_shelf", "shorts_shelf")

        const val BOTTOM_BAR_ZONE = 0.12f
        const val MAX_NODES = 3000
        const val MIN_INTERVAL_MS = 120L

        val YT_DARK_BG = Color.parseColor("#0F0F0F")
        val YT_LIGHT_BG = Color.WHITE
        val FEED_DARK_BG = Color.parseColor("#272727")
        val FEED_LIGHT_BG = Color.parseColor("#F2F2F2")
    }
}
