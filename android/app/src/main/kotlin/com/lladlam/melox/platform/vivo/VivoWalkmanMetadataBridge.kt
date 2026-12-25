package com.lladlam.melox.platform.vivo

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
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
 * OriginOS Atomic Walkman bridge for the legacy MediaBrowserCompat controller.
 *
 * 1) Walkman (`CooperateController`) reads `support_event` and `DURATION` on every
 *    metadata update, but only broadcasts a fresh song-info bundle when the song's
 *    title/artist/id actually changes. So every queue item must already carry
 *    `support_event` *before* it becomes current — we stamp queue items in small
 *    background batches ahead of time instead of rewriting metadata after the fact.
 * 2) Lyrics are pushed independently of MeloX's lyric-as-title/notification toggles,
 *    using the `lrc_change` session-extras action Walkman listens for.
 */
object VivoWalkmanMetadataBridge {
    const val KEY_SUPPORT_EVENT = "vivomusicmix.media.metadata.support_event"
    const val KEY_LOOP_MODE = "vivomusicmix.media.metadata.LOOP_MODE"
    const val ACTION_PLAY_MODE = "vivomusicmix.media.action.PLAY_MODE"

    private const val TAG = "VivoWalkmanBridge"
    private const val KEY_EXTRA_ACTION = "vivomusicmix.meida.extra.key.action"
    private const val ACTION_LRC_CHANGE = "vivomusicmix.extra.lrc_change"

    private const val EVENT_PLAY_CONTROL = 1L
    private const val EVENT_MUSIC_INFO = 1L shl 1
    private const val EVENT_MUSIC_IMAGE = 1L shl 2
    private const val EVENT_LYRICS = 1L shl 3
    private const val EVENT_SEEK_POSITION = 1L shl 4
    private const val EVENT_FAVORITE = 1L shl 6
    private const val EVENT_LOOP_MODE = 1L shl 7

    private val SUPPORTED_EVENTS = EVENT_PLAY_CONTROL or EVENT_MUSIC_INFO or
        EVENT_MUSIC_IMAGE or EVENT_LYRICS or EVENT_SEEK_POSITION or
        EVENT_FAVORITE or EVENT_LOOP_MODE

    @Volatile
    var updating: Boolean = false
        private set

    private var appContextRef: WeakReference<Context>? = null
    private var playerRef: WeakReference<Player>? = null
    private var sessionRef: WeakReference<MediaSession>? = null
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var lyricJob: Job? = null
    private var lastLyricMediaId: String? = null
    private var lastPublishedLrcKey: String? = null
    private var stampScheduled = false

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (updating) return
            val needsStamp = events.contains(Player.EVENT_TIMELINE_CHANGED) ||
                events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION) ||
                events.contains(Player.EVENT_REPEAT_MODE_CHANGED) ||
                events.contains(Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED)
            if (needsStamp) scheduleQueueStamp()
            val id = player.currentMediaItem?.mediaId
            if (id != lastLyricMediaId) {
                lastLyricMediaId = id
                loadAndPublishLyrics()
            }
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (updating) return
            stampCurrentNow()
            scheduleQueueStamp()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (updating) return
            lastLyricMediaId = mediaItem?.mediaId
            loadAndPublishLyrics()
        }
    }

    fun attach(context: Context, player: Player, session: MediaSession?) {
        playerRef?.get()?.removeListener(listener)
        appContextRef = WeakReference(context.applicationContext)
        playerRef = WeakReference(player)
        sessionRef = session?.let { WeakReference(it) }
        player.addListener(listener)
        lastLyricMediaId = player.currentMediaItem?.mediaId
        scheduleQueueStamp()
        loadAndPublishLyrics()
    }

    private fun stampCurrentNow() {
        if (updating) return
        val p = playerRef?.get() ?: return
        val idx = p.currentMediaItemIndex
        if (idx !in 0 until p.mediaItemCount) return
        val item = p.getMediaItemAt(idx)
        val loopCode = loopModeCode(p).toLong()
        if (!needsStamp(item, loopCode)) return
        updating = true
        try {
            p.replaceMediaItem(idx, withBridgeExtras(item, loopCode))
        } catch (e: Exception) {
            Log.w(TAG, "current metadata stamp failed", e)
        } finally {
            updating = false
        }
    }

    private fun scheduleQueueStamp() {
        if (updating || stampScheduled) return
        stampScheduled = true
        handler.post { runStampBatch() }
    }

    private fun needsStamp(item: MediaItem, loopCode: Long): Boolean {
        val ex = item.mediaMetadata.extras ?: return true
        val sup = ex.getLong(KEY_SUPPORT_EVENT, Long.MIN_VALUE)
        val lp = ex.getLong(KEY_LOOP_MODE, Long.MIN_VALUE)
        return sup != SUPPORTED_EVENTS || lp != loopCode
    }

    private fun withBridgeExtras(item: MediaItem, loopCode: Long): MediaItem {
        val extras = Bundle(item.mediaMetadata.extras ?: Bundle())
        extras.putLong(KEY_SUPPORT_EVENT, SUPPORTED_EVENTS)
        extras.putLong(KEY_LOOP_MODE, loopCode)
        val meta = item.mediaMetadata.buildUpon().setExtras(extras).build()
        return item.buildUpon().setMediaMetadata(meta).build()
    }

    private fun runStampBatch() {
        stampScheduled = false
        if (updating) return
        val p = playerRef?.get() ?: return
        val count = p.mediaItemCount
        if (count == 0) return
        val loopCode = loopModeCode(p).toLong()
        val cur = p.currentMediaItemIndex.coerceIn(0, count - 1)

        // Prioritise current item and upcoming items, then the rest of the queue.
        val order = ArrayList<Int>(count)
        order.add(cur)
        for (i in (cur + 1) until count) order.add(i)
        for (i in (count - 1) downTo 0) if (i < cur) order.add(i)

        val toStamp = ArrayList<Int>()
        for (i in order) {
            if (needsStamp(p.getMediaItemAt(i), loopCode)) toStamp.add(i)
        }
        if (toStamp.isEmpty()) return

        val batch = toStamp.take(40)
        updating = true
        try {
            for (idx in batch) {
                if (idx !in 0 until p.mediaItemCount) continue
                val item = p.getMediaItemAt(idx)
                if (!needsStamp(item, loopCode)) continue
                p.replaceMediaItem(idx, withBridgeExtras(item, loopCode))
            }
        } catch (e: Exception) {
            Log.w(TAG, "queue metadata stamp failed", e)
        } finally {
            updating = false
        }
        if (toStamp.size > batch.size) {
            handler.postDelayed({ runStampBatch() }, 24L)
        }
    }

    private fun loadAndPublishLyrics() {
        lyricJob?.cancel()
        val player = playerRef?.get() ?: return
        val session = sessionRef?.get() ?: return
        val ctx = appContextRef?.get() ?: return
        val item = player.currentMediaItem ?: return
        val mediaId = item.mediaId
        if (mediaId.isBlank()) return

        val metaDur = item.mediaMetadata.durationMs?.takeIf { it > 0L }
        val durMs = metaDur ?: runCatching {
            player.duration.takeIf { it > 0L && it != androidx.media3.common.C.TIME_UNSET } ?: 0L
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
            if (!isActive) return@launch
            if (playerRef?.get()?.currentMediaItem?.mediaId != mediaId) return@launch
            val lrc = doc?.let { VivoOriginOsLyricsBridge.buildLrc(it) }
            if (lrc.isNullOrBlank()) {
                Log.i(TAG, "Walkman LRC empty mediaId=$mediaId canPublish=${doc?.let(VivoOriginOsLyricsBridge::canPublish)}")
                return@launch
            }
            publishLrc(session, mediaId, lrc)
        }
    }

    private fun publishLrc(session: MediaSession, mediaId: String, lrc: String) {
        val key = "$mediaId|${lrc.hashCode()}|${lrc.length}"
        if (key == lastPublishedLrcKey) return
        runCatching {
            val platform = PlatformLyricsSessionAccess.get(session)
            val extras = Bundle(platform.controller.extras ?: Bundle())
            extras.putString(KEY_EXTRA_ACTION, ACTION_LRC_CHANGE)
            extras.putString(VivoOriginOsLyricsBridge.KEY_MEDIA_ID, mediaId)
            extras.putString(VivoOriginOsLyricsBridge.KEY_LYRIC, lrc)
            platform.setExtras(extras)
            lastPublishedLrcKey = key
            Log.i(TAG, "Walkman LRC pushed mediaId=$mediaId chars=${lrc.length}")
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
        scheduleQueueStamp()
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    private fun loopModeCode(player: Player): Int = when {
        player.shuffleModeEnabled -> 3
        player.repeatMode == Player.REPEAT_MODE_ONE -> 2
        else -> 1
    }
}
