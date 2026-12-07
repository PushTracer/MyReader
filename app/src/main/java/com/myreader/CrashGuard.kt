package com.myreader

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight uncaught-exception crash logger so any device/tablet ROM crash
 * leaves a copyable diagnostic stack trace on the very next launch.
 */
object CrashGuard {

    private const val CRASH_FILE = "last_crash_report.txt"

    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val report = buildReport(thread, throwable)
                File(appContext.filesDir, CRASH_FILE).writeText(report, Charsets.UTF_8)
                appContext.getExternalFilesDir("logs")?.let { logDir ->
                    logDir.mkdirs()
                    File(logDir, CRASH_FILE).writeText(report, Charsets.UTF_8)
                }
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun readPendingCrashReport(context: Context): String? {
        return runCatching {
            val f = File(context.applicationContext.filesDir, CRASH_FILE)
            if (f.exists() && f.length() > 0L) f.readText(Charsets.UTF_8).take(8000) else null
        }.getOrNull()
    }

    fun clearPendingCrashReport(context: Context) {
        runCatching { File(context.applicationContext.filesDir, CRASH_FILE).delete() }
    }

    private fun buildReport(thread: Thread, throwable: Throwable): String {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        return buildString {
            appendLine("MyReader Crash Report")
            appendLine("Time: $ts")
            appendLine("Version: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Thread: ${thread.name}")
            appendLine("---")
            append(sw.toString())
        }
    }
}
