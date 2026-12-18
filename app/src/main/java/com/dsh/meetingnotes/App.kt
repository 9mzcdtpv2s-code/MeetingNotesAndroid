package com.dsh.meetingnotes

import android.app.Application
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * 全局崩溃兜底：未捕获异常不再直接"闪退回桌面、啥也不知道"，
 * 而是把堆栈写进 filesDir/crash.log，下次打开 App 时弹出来给用户看。
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val text = "时间：${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                    .format(System.currentTimeMillis())}\n" +
                    "线程：${thread.name}\n" +
                    sw.toString()
                crashFile().writeText(text)
            } catch (_: Throwable) {
            }
            // 交回系统默认处理，让进程正常结束
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun crashFile(): File = File(filesDir, "crash.log")

    /** 脚印日志：在关键路径上埋点，定位"点停止后到底死在哪一步"。 */
    fun stepFile(): File = File(filesDir, "step.log")

    fun step(msg: String) {
        try {
            val line = "${java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
                .format(System.currentTimeMillis())}  $msg\n"
            stepFile().appendText(line)
        } catch (_: Throwable) {
        }
    }

    fun clearSteps() {
        try { stepFile().writeText("") } catch (_: Throwable) {}
    }

    /** 读取脚印日志；没有就返回 null */
    fun readSteps(): String? {
        return try {
            val f = stepFile()
            if (!f.exists()) return null
            val s = f.readText()
            if (s.isBlank()) null else s
        } catch (_: Throwable) {
            null
        }
    }

    /** 读取并清空上次崩溃日志；没有就返回 null */
    fun readCrash(): String? {
        return try {
            val f = crashFile()
            if (!f.exists()) return null
            val s = f.readText()
            f.delete()
            if (s.isBlank()) null else s
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val TAG = "App"
    }
}
