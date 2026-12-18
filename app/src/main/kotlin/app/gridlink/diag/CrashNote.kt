package app.gridlink.diag

import android.content.Context
import android.os.Build
import app.gridlink.BuildConfig
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The last crash, written to the app's own files and nowhere else, so a report can carry it.
 *
 * 🔴 This app collects nothing (Tate's call, 2026-08-10): there is no crash service and nothing
 * here sends anything. GitHub #49 is why it exists: "Gridlink stopped working" when the Wi-Fi goes
 * off, on one Android 12 phone, never reproduced anywhere else, with no stack to read. The note is
 * written as the process dies and only ever leaves the phone inside the Send feedback email, where
 * the user sees every line of it in their composer and can delete it before sending.
 *
 * The previous handler is always called afterwards, so the system's own crash dialog and process
 * death are exactly what they were.
 */
object CrashNote {
    private const val FILE = "last-crash.txt"

    // Kept short: the note rides in a mailto: link, and some mail apps drop or cut a long one.
    private const val MAX_CHARS = 3_000

    /** Only a recent crash is worth a line in a new report; an old one is about another version. */
    private const val MAX_AGE_MS = 14L * 24 * 60 * 60 * 1000

    fun install(context: Context) {
        val file = File(context.applicationContext.filesDir, FILE)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { file.writeText(describe(thread.name, error)) }
            previous?.uncaughtException(thread, error)
        }
    }

    /** The saved note, if there is a recent one, for the feedback email's body. */
    fun recent(context: Context): String? {
        val file = File(context.applicationContext.filesDir, FILE)
        if (!file.exists() || System.currentTimeMillis() - file.lastModified() > MAX_AGE_MS) return null
        return runCatching { file.readText() }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    internal fun describe(threadName: String, error: Throwable, now: Date = Date()): String {
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm z", Locale.US).format(now)
        return buildString {
            append("Gridlink ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            append(", Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            append(", ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
            append(stamp).append(", thread ").append(threadName).append('\n')
            append(trace)
        }.take(MAX_CHARS)
    }
}
