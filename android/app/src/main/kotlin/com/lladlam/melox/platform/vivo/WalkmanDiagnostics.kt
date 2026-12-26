package com.lladlam.melox.platform.vivo

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 诊断用：把系统/外部控制器对播放状态的操作写到
 * Android/data/<pkg>/files/walkman_diag.log，
 * 用来定位 vivo 息屏约 3 分钟后自动暂停是谁发起的。
 */
object WalkmanDiagnostics {
    private val lock = Any()
    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    private fun logFile(context: Context): File {
        val dir = context.getExternalFilesDir(null) ?: context.filesDir
        return File(dir, "walkman_diag.log")
    }

    fun log(context: Context, message: String) {
        try {
            synchronized(lock) {
                val line = timeFormat.format(Date()) +
                    " [" + SystemClock.elapsedRealtime() + "] " + message + "\n"
                logFile(context).appendText(line)
            }
        } catch (_: Throwable) {
            // 诊断日志失败不影响播放
        }
    }

    fun cmdName(command: Int): String = when (command) {
        1 -> "PLAY_PAUSE(1)"
        2 -> "SEEK_BACK(2)"
        3 -> "SEEK_FORWARD(3)"
        4 -> "SEEK_TO_PREVIOUS(4)"
        5 -> "SEEK_TO_NEXT(5)"
        6 -> "SEEK_TO_PREVIOUS_MEDIA_ITEM(6)"
        7 -> "SEEK_TO_NEXT_MEDIA_ITEM(7)"
        else -> "CMD_" + command
    }

    fun stack(maxFrames: Int = 14): String {
        val frames = Throwable().stackTrace
        return frames.drop(1).take(maxFrames).joinToString(" <- ") { frame ->
            frame.className.substringAfterLast('.') + "." + frame.methodName + ":" + frame.lineNumber
        }
    }
}
