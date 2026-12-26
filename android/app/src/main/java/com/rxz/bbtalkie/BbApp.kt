package com.rxz.bbtalkie

import android.app.Application
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 捕获未处理异常并落盘，下次启动显示在日志区，便于定位问题 */
class BbApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            try {
                val sw = StringWriter()
                e.printStackTrace(PrintWriter(sw))
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
                File(filesDir, "last_crash.txt").writeText("$ts thread=${thread.name}\n$sw")
            } catch (_: Throwable) {
            }
            prev?.uncaughtException(thread, e)
        }
        try {
            val f = File(filesDir, "last_crash.txt")
            if (f.exists()) {
                val text = f.readText()
                f.delete()
                if (text.isNotBlank()) {
                    AppState.log("=== 上次崩溃记录 ===")
                    AppState.log(text.take(1200))
                }
            }
        } catch (_: Throwable) {
        }
    }
}
