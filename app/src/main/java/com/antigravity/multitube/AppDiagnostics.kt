package com.antigravity.multitube

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Lightweight local-only diagnostics ring buffer for monitoring app errors,
 * WebView renderer crashes, page load failures, and memory trim events.
 * Nothing is sent over the network.
 */
object AppDiagnostics {
    private const val MAX_ENTRIES = 120
    private val entries = CopyOnWriteArrayList<String>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun log(tag: String, message: String) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        val line = "[$ts] $tag: $message"
        entries.add(line)
        while (entries.size > MAX_ENTRIES) {
            entries.removeAt(0)
        }
    }

    fun dumpText(): String {
        if (entries.isEmpty()) {
            return "No errors or warnings recorded yet."
        }
        return entries.asReversed().joinToString("\n")
    }

    fun count(): Int = entries.size

    fun clear() {
        entries.clear()
    }
}
