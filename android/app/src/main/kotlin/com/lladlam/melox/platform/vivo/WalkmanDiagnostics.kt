package com.lladlam.melox.platform.vivo

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 诊断用：把系统/外部控制器对播放状态的操作写到
 * Android/data/<pkg>/files/walkman_diag.log，
 * 并镜像到公共下载目录 Download/MeloXDiag/walkman_diag.log（MediaStore），
 * 用来定位 vivo 息屏约 3 分钟后自动暂停是谁发起的。
 */
object WalkmanDiagnostics {
    private val lock = Any()
    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val mediaBuffer = StringBuilder()
    private var mediaUri: Uri? = null

    private fun candidateFiles(context: Context): List<File> {
        val files = ArrayList<File>()
        context.getExternalFilesDir(null)?.let { files.add(File(it, "walkman_diag.log")) }
        files.add(File("/storage/emulated/0/Android/data/" + context.packageName + "/files/walkman_diag.log"))
        files.add(File(context.filesDir, "walkman_diag.log"))
        return files
    }

    private fun flushMediaStore(context: Context) {
        if (Build.VERSION.SDK_INT < 29) return
        try {
            var uri = mediaUri
            if (uri == null) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, "walkman_diag.log")
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MeloXDiag")
                }
                uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                mediaUri = uri
            }
            if (uri != null) {
                context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                    out.write(mediaBuffer.toString().toByteArray(Charsets.UTF_8))
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun log(context: Context, message: String) {
        try {
            synchronized(lock) {
                val line = timeFormat.format(Date()) +
                    " [" + SystemClock.elapsedRealtime() + "] " + message + "\n"
                for (file in candidateFiles(context)) {
                    try {
                        file.parentFile?.mkdirs()
                        file.appendText(line)
                    } catch (_: Throwable) {
                    }
                }
                mediaBuffer.append(line)
                flushMediaStore(context)
            }
        } catch (_: Throwable) {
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
