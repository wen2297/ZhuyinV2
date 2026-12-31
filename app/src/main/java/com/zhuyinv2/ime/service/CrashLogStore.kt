package com.zhuyinv2.ime.service

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Strictly offline, privacy-safe local crash recorder.
 *
 * Writes ONLY: timestamp, Android SDK/release, thread name, exception class name,
 * and stack trace into private app storage (`filesDir/last_crash.txt`).
 * NEVER records any typed characters, composing buffer, left context, or lexicon entries.
 * Zero INTERNET permissions.
 */
object CrashLogStore {
    const val CRASH_FILE_NAME = "last_crash.txt"
    private const val MAX_LOG_CHARS = 16_384

    private val installed = AtomicBoolean(false)

    fun crashFile(context: Context): File = File(context.applicationContext.filesDir, CRASH_FILE_NAME)

    fun install(context: Context, appVersion: String = "2.5.1") {
        if (!installed.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                writeCrash(
                    file = crashFile(appCtx),
                    threadName = thread.name,
                    throwable = throwable,
                    appVersion = appVersion,
                )
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    internal fun formatCrashReport(
        threadName: String,
        throwable: Throwable,
        appVersion: String,
        sdkInt: Int = Build.VERSION.SDK_INT,
        release: String = Build.VERSION.RELEASE ?: "unknown",
        timestampMs: Long = System.currentTimeMillis(),
    ): String {
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date(timestampMs))
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        val trace = sw.toString()
        val header = buildString {
            appendLine("Time: $ts")
            appendLine("App: ZhuyinV2 $appVersion")
            appendLine("Android: $release (SDK $sdkInt)")
            appendLine("Thread: $threadName")
            appendLine("Exception: ${throwable.javaClass.name}")
            appendLine("---")
        }
        val combined = header + trace
        return if (combined.length > MAX_LOG_CHARS) {
            combined.substring(0, MAX_LOG_CHARS)
        } else {
            combined
        }
    }

    fun writeCrash(file: File, threadName: String, throwable: Throwable, appVersion: String) {
        val report = formatCrashReport(threadName, throwable, appVersion)
        file.parentFile?.mkdirs()
        file.writeText(report, Charsets.UTF_8)
    }

    fun readLatest(context: Context): String? = runCatching {
        val f = crashFile(context)
        if (f.exists() && f.length() > 0L) f.readText(Charsets.UTF_8) else null
    }.getOrNull()

    fun clear(context: Context) {
        runCatching {
            val f = crashFile(context)
            if (f.exists()) f.delete()
        }
    }
}
