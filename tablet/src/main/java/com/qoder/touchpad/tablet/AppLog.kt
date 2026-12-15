package com.qoder.touchpad.tablet

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 轻量运行日志：写入应用私有目录，界面内可查看、复制，便于排查问题。 */
object AppLog {
    private const val MAX_BYTES = 256 * 1024L
    private const val KEEP_BYTES = 128 * 1024
    private val lock = Any()
    @Volatile private var logFile: File? = null
    @Volatile private var crashHandlerInstalled = false

    fun init(context: Context) {
        if (logFile != null) return
        synchronized(lock) {
            if (logFile == null) {
                logFile = File(context.applicationContext.filesDir, "touchpad.log")
            }
            if (!crashHandlerInstalled) {
                crashHandlerInstalled = true
                val previous = Thread.getDefaultUncaughtExceptionHandler()
                Thread.setDefaultUncaughtExceptionHandler { t, e ->
                    e("Crash", "未捕获异常 ${t.name}: ${e.javaClass.name}: ${e.message}", e)
                    try {
                        previous?.uncaughtException(t, e)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    fun i(tag: String, msg: String) = write("I", tag, msg, null)
    fun w(tag: String, msg: String, tr: Throwable? = null) = write("W", tag, msg, tr)
    fun e(tag: String, msg: String, tr: Throwable? = null) = write("E", tag, msg, tr)

    private fun write(level: String, tag: String, msg: String, tr: Throwable?) {
        val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val line = buildString {
            append(time).append(' ').append(level).append('/').append(tag).append(": ").append(msg)
            if (tr != null) {
                append('\n').append(Log.getStackTraceString(tr))
            }
        }
        try {
            when (level) {
                "E" -> Log.e(tag, msg, tr)
                "W" -> Log.w(tag, msg, tr)
                else -> Log.i(tag, msg)
            }
        } catch (_: Throwable) {
        }
        synchronized(lock) {
            val f = logFile ?: return
            try {
                if (f.exists() && f.length() > MAX_BYTES) trim(f)
                f.parentFile?.mkdirs()
                FileOutputStream(f, true).bufferedWriter().use {
                    it.write(line)
                    it.write("\n")
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun trim(f: File) {
        try {
            val bytes = f.readBytes()
            val start = (bytes.size - KEEP_BYTES).coerceAtLeast(0)
            var cut = start
            while (cut < bytes.size && bytes[cut].toInt() != '\n'.code) cut++
            if (cut < bytes.size) cut++
            f.writeBytes(bytes.copyOfRange(cut, bytes.size))
        } catch (_: Throwable) {
        }
    }

    fun read(): String {
        synchronized(lock) {
            val f = logFile ?: return ""
            return try {
                if (f.exists()) f.readText() else ""
            } catch (_: Throwable) {
                ""
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            val f = logFile ?: return
            try {
                f.writeText("")
            } catch (_: Throwable) {
            }
        }
    }
}
