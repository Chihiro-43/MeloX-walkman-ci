package com.lladlam.melox.platform.vivo

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.PlatformLyricsSessionAccess
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.lladlam.melox.ui.player.MeloXProviderLyricsLoader
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Lightweight OriginOS Atomic Walkman bridge for the legacy MediaBrowserCompat controller.
 *
 * `support_event` and `durationMs` are now declared at MediaItem build time by patches,
 * so the bridge never rewrites queue items (which used to retrigger onMediaItemTransition
 * and buffering side effects). It only handles lyrics push (with delayed re-push after
 * Walkman (re)binding) and loop-mode commands.
 */
object VivoWalkmanMetadataBridge {
    const val KEY_SUPPORT_EVENT = "vivomusicmix.media.metadata.support_event"
    const val KEY_LOOP_MODE = "vivomusicmix.media.metadata.LOOP_MODE"
    const val ACTION_PLAY_MODE = "vivomusicmix.media.action.PLAY_MODE"

    private const val TAG = "VivoWalkmanBridge"
    private const val KEY_EXTRA_ACTION = "vivomusicmix.meida.extra.key.action"
    private const val ACTION_LRC_CHANGE = "vivomusicmix.extra.lrc_change"

    private var appContextRef: WeakReference<Context>? = null
    private var playerRef: WeakReference<Player>? = null
    private var sessionRef: WeakReference<MediaSession>? = null
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var lyricJob: Job? = null
    private var lastLyricMediaId: String? = null
    private var currentLrc: Pair<String, String>? = null
    private var lyricGen = 0

    private val repushRunnables = ArrayList<Runnable>()
    private var connectRepushToken = 0

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            connectRepushToken++
            lastLyricMediaId = mediaItem?.mediaId
            currentLrc = null
            loadAndPublishLyrics()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val p = playerRef?.get() ?: return
            val id = p.currentMediaItem?.mediaId ?: return
            if (currentLrc == null && (id != lastLyricMediaId || lyricJob == null)) {
                lastLyricMediaId = id
                loadAndPublishLyrics()
            }
        }
    }

    fun attach(context: Context, player: Player, session: MediaSession?) {
        playerRef?.get()?.removeListener(listener)
        clearRepush()
        appContextRef = WeakReference(context.applicationContext)
        playerRef = WeakReference(player)
        sessionRef = session?.let { WeakReference(it) }
        player.addListener(listener)
        lastLyricMediaId = player.currentMediaItem?.mediaId
        loadAndPublishLyrics()
    }

    fun onControllerConnected(packageName: String) {
        if (packageName != "com.vivo.musicwidgetmix") return
        handler.post {
            Log.i(TAG, "Walkman controller connected, scheduling lyric refresh")
            val p = playerRef?.get() ?: return@post
            val targetId = p.currentMediaItem?.mediaId ?: return@post
            val token = ++connectRepushToken
            for (delayMs in longArrayOf(600L, 1800L, 3600L)) {
                handler.postDelayed({
                    if (token != connectRepushToken) return@postDelayed
                    val cur = playerRef?.get()?.currentMediaItem ?: return@postDelayed
                    if (cur.mediaId != targetId) return@postDelayed
                    val cached = currentLrc
                    if (cached != null && cached.first == targetId) {
                        publishLrc(targetId, cached.second, force = true)
                    } else if (lyricJob?.isActive != true) {
                        loadAndPublishLyrics()
                    }
                }, delayMs)
            }
        }
    }

    private fun loadAndPublishLyrics() {
        lyricJob?.cancel()
        clearRepush()
        val player = playerRef?.get() ?: return
        val ctx = appContextRef?.get() ?: return
        val item = player.currentMediaItem ?: return
        val mediaId = item.mediaId
        if (mediaId.isBlank()) return

        val gen = ++lyricGen
        val metaDur = item.mediaMetadata.durationMs?.takeIf { it > 0L }
        val extraDur = item.mediaMetadata.extras?.getLong("melox.track.duration_ms", 0L)?.takeIf { it > 0L }
        val durMs = metaDur ?: extraDur ?: runCatching {
            player.duration.takeIf { it > 0L && it != C.TIME_UNSET } ?: 0L
        }.getOrDefault(0L)
        val lyricTitle = item.mediaMetadata.title?.toString().orEmpty()
        val lyricArtist = item.mediaMetadata.artist?.toString().orEmpty()
        val lyricAlbum = item.mediaMetadata.albumTitle?.toString().orEmpty()
        val lyricArt = item.mediaMetadata.artworkUri?.toString()

        lyricJob = scope.launch {
            val doc = withContext(Dispatchers.IO) {
                runCatching {
                    MeloXProviderLyricsLoader.load(
                        context = ctx,
                        mediaId = mediaId,
                        title = lyricTitle,
                        artist = lyricArtist,
                        album = lyricAlbum,
                        artworkUrl = lyricArt,
                        durationMs = durMs,
                        onUpgrade = null,
                    )
                }.onFailure { Log.w(TAG, "Walkman lyric load threw", it) }.getOrNull()
            }
            if (!isActive || gen != lyricGen) return@launch
            if (playerRef?.get()?.currentMediaItem?.mediaId != mediaId) return@launch
            val lrc = doc?.let { VivoOriginOsLyricsBridge.buildLrc(it) }
            if (lrc.isNullOrBlank()) {
                Log.i(TAG, "Walkman LRC empty mediaId=$mediaId")
                return@launch
            }
            currentLrc = mediaId to lrc
            publishLrc(mediaId, lrc, force = false)
            scheduleRepush(mediaId, lrc, gen)
        }
    }

    private fun scheduleRepush(mediaId: String, lrc: String, gen: Int) {
        for (delayMs in longArrayOf(1200L, 3000L, 6000L)) {
            val r = Runnable {
                if (gen != lyricGen) return@Runnable
                val p = playerRef?.get() ?: return@Runnable
                if (p.currentMediaItem?.mediaId != mediaId) return@Runnable
                publishLrc(mediaId, lrc, force = true)
            }
            repushRunnables.add(r)
            handler.postDelayed(r, delayMs)
        }
    }

    private fun clearRepush() {
        for (r in repushRunnables) handler.removeCallbacks(r)
        repushRunnables.clear()
    }

    private fun publishLrc(mediaId: String, lrc: String, force: Boolean) {
        val session = sessionRef?.get() ?: return
        runCatching {
            val platform = PlatformLyricsSessionAccess.get(session)
            val extras = Bundle(platform.controller.extras ?: Bundle())
            extras.putString(KEY_EXTRA_ACTION, ACTION_LRC_CHANGE)
            extras.putString(VivoOriginOsLyricsBridge.KEY_MEDIA_ID, mediaId)
            extras.putString(VivoOriginOsLyricsBridge.KEY_LYRIC, lrc)
            platform.setExtras(extras)
            Log.i(TAG, "Walkman LRC pushed mediaId=$mediaId chars=${lrc.length} force=$force")
        }.onFailure {
            Log.w(TAG, "Walkman LRC push failed", it)
        }
    }

    fun setLoopMode(player: Player?, args: Bundle): ListenableFuture<SessionResult> {
        val p = player ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
        when (args.getInt(KEY_LOOP_MODE, 1)) {
            2 -> {
                p.shuffleModeEnabled = false
                p.repeatMode = Player.REPEAT_MODE_ONE
            }
            3 -> {
                p.shuffleModeEnabled = true
                p.repeatMode = Player.REPEAT_MODE_ALL
            }
            else -> {
                p.shuffleModeEnabled = false
                p.repeatMode = Player.REPEAT_MODE_ALL
            }
        }
        // Reflect LOOP_MODE on current item metadata so Walkman loop icon refreshes.
        // Title/artist/mediaId are unchanged so Walkman does not treat it as a song change.
        val idx = p.currentMediaItemIndex
        if (idx in 0 until p.mediaItemCount) {
            runCatching {
                val item = p.getMediaItemAt(idx)
                val extras = Bundle(item.mediaMetadata.extras ?: Bundle())
                extras.putLong(KEY_SUPPORT_EVENT, 223L)
                extras.putLong(KEY_LOOP_MODE, loopModeCode(p).toLong())
                val meta = item.mediaMetadata.buildUpon().setExtras(extras).build()
                p.replaceMediaItem(idx, item.buildUpon().setMediaMetadata(meta).build())
            }
        }
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    private fun loopModeCode(player: Player): Int = when {
        player.shuffleModeEnabled -> 3
        player.repeatMode == Player.REPEAT_MODE_ONE -> 2
        else -> 1
    }
}
