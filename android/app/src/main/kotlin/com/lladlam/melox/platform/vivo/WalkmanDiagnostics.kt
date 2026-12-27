package com.lladlam.melox.platform.vivo

import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import android.view.KeyEvent
import androidx.media3.session.MediaSession
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object WalkmanDiagnostics {
    private const val FILE_NAME = "walkman_diag.txt"
    private val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val buffer = StringBuilder()
    private var appContext: Context? = null
    private var mediaUri: Uri? = null
    @Volatile private var screenOffAt = 0L

    fun init(context: Context) {
        appContext = context.applicationContext
        runCatching {
            val app = context.applicationContext
            val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    val am = c?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    val outs = am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                        ?.joinToString(",") { "${it.type}:${it.productName}" }
                    log("audio_noisy_broadcast action=${intent?.action} outputs=$outs")
                }
            }
            if (Build.VERSION.SDK_INT >= 33) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                app.registerReceiver(receiver, filter)
            }
        }
    }

    fun markScreenOff() {
        screenOffAt = SystemClock.elapsedRealtime()
    }

    fun markScreenOn() {
        screenOffAt = 0L
    }

    fun inSleepWindow(): Boolean {
        val start = screenOffAt
        if (start == 0L) return false
        val elapsed = SystemClock.elapsedRealtime() - start
        return elapsed in 150_000L..240_000L
    }

    fun shouldSwallowMediaButton(intent: Intent, controllerInfo: MediaSession.ControllerInfo): Boolean {
        val keyEvent = intent.extras?.get(Intent.EXTRA_KEY_EVENT) as? KeyEvent
        val isMediaButton = intent.action == Intent.ACTION_MEDIA_BUTTON
        val isPause = keyEvent != null && (
            keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE ||
                keyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            )
        val synthetic = keyEvent != null && keyEvent.eventTime == 0L && keyEvent.downTime == 0L
        val swallow = isMediaButton && isPause && synthetic
        log("media_button action=${intent.action} pkg=${controllerInfo.packageName} uid=${controllerInfo.uid} trusted=${controllerInfo.isTrusted} key=$keyEvent swallow=$swallow")
        return swallow
    }

    fun shouldSwallowPauseCommand(
        playerCommand: Int,
        playWhenReady: Boolean,
        controllerPackage: String,
        controllerUid: Int,
        screenInteractive: Boolean,
    ): Boolean {
        val swallow = playerCommand == androidx.media3.common.Player.COMMAND_PLAY_PAUSE &&
            playWhenReady && !screenInteractive && inSleepWindow()
        if (swallow) {
            log("SWALLOW_PAUSE_CMD cmd=$playerCommand pkg=$controllerPackage uid=$controllerUid offFor=${if (screenOffAt == 0L) -1L else SystemClock.elapsedRealtime() - screenOffAt}")
        }
        return swallow
    }

    fun cmdName(cmd: Int): String {
        return when (cmd) {
            androidx.media3.common.Player.COMMAND_PLAY_PAUSE -> "PLAY_PAUSE"
            androidx.media3.common.Player.COMMAND_SEEK_TO_NEXT -> "NEXT"
            androidx.media3.common.Player.COMMAND_SEEK_TO_PREVIOUS -> "PREV"
            androidx.media3.common.Player.COMMAND_STOP -> "STOP"
            else -> "CMD_$cmd"
        }
    }

    fun stack(): String = Throwable().stackTrace.take(12).joinToString(" <-") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }

    fun log(msg: String) {
        synchronized(this) {
            val line = "${timeFmt.format(Date())} [${SystemClock.elapsedRealtime()}] $msg"
            buffer.append(line).append('\n')
            if (buffer.length > 200_000) buffer.delete(0, buffer.length - 120_000)
            val text = buffer.toString()
            val ctx = appContext ?: return
            try {
                val dir = ctx.getExternalFilesDir(null)
                if (dir != null) {
                    val f = File(dir, FILE_NAME)
                    f.writeText(text)
                }
            } catch (ignored: Throwable) {
            }
            try {
                val f = File(ctx.filesDir, FILE_NAME)
                f.writeText(text)
            } catch (ignored: Throwable) {
            }
            try {
                if (Build.VERSION.SDK_INT >= 29) {
                    val resolver = ctx.contentResolver
                    var uri = mediaUri
                    if (uri == null) {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, FILE_NAME)
                            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                            put(MediaStore.Downloads.RELATIVE_PATH, "Download/MeloXDiag")
                        }
                        uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        mediaUri = uri
                    }
                    if (uri != null) {
                        resolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) }
                    }
                }
            } catch (ignored: Throwable) {
            }
        }
    }
}
