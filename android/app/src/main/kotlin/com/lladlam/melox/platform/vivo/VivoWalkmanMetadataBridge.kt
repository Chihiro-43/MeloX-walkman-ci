package com.lladlam.melox.platform.vivo

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.HeartRating
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Rating
import androidx.media3.session.MediaSession
import androidx.media3.session.PlatformLyricsSessionAccess
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.lladlam.melox.core.account.NeteaseSessionStore
import com.lladlam.melox.core.library.NeteaseLibraryClient
import com.lladlam.melox.core.music.model.MusicArtistRef
import com.lladlam.melox.core.music.model.MusicResourceId
import com.lladlam.melox.core.music.model.MusicSource
import com.lladlam.melox.core.music.model.MusicTrack
import com.lladlam.melox.core.music.model.ProviderTrackMetadata
import com.lladlam.melox.core.music.model.TrackAvailability
import com.lladlam.melox.core.music.provider.FavoriteCapability
import com.lladlam.melox.core.music.provider.FavoriteStateCapability
import com.lladlam.melox.core.music.provider.MeloXMusicProviders
import com.lladlam.melox.core.music.provider.MeloXUnifiedFavorites
import com.lladlam.melox.core.network.NeteaseFavoriteSync
import com.lladlam.melox.core.network.NeteaseSearchClient
import com.lladlam.melox.playback.PlaybackTrackIdentity
import com.lladlam.melox.playback.ProviderPlaybackRuntime
import com.lladlam.melox.ui.player.MeloXProviderLyricsLoader
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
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

    // --- Atomic Walkman heart favorite state (keyed by "<sourceId>:<value>") ---
    private const val WALKMAN_PACKAGE = "com.vivo.musicwidgetmix"
    private const val SUPPORT_EVENT_VALUE = 223L
    private const val NETEASE_IDS_TTL_MS = 5 * 60 * 1000L
    private const val FAV_QUERY_TIMEOUT_MS = 12_000L

    private val likedByKey = ConcurrentHashMap<String, Boolean>()
    private val inFlightQueryKeys = ConcurrentHashMap.newKeySet<String>()
    private val neteaseIdsMutex = Mutex()
    private val wrapperCache: MutableMap<Player, WalkmanPlayerWrapper> =
        Collections.synchronizedMap(WeakHashMap())

    @Volatile private var neteaseLikedIds: MutableSet<Long>? = null
    @Volatile private var neteaseIdsCookie: String = ""
    @Volatile private var neteaseIdsFetchedAt: Long = 0L
    @Volatile private var onFavoriteStateChanged: (() -> Unit)? = null

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            connectRepushToken++
            lastLyricMediaId = mediaItem?.mediaId
            currentLrc = null
            refreshFavoriteState()
            loadAndPublishLyrics()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val p = playerRef?.get() ?: return
            val id = p.currentMediaItem?.mediaId ?: return
            if (currentLrc == null && (id != lastLyricMediaId || lyricJob == null)) {
                lastLyricMediaId = id
                loadAndPublishLyrics()
            }
            if (!likedByKey.containsKey(trackKeyOf(mediaItemOrNull(p), itemMediaIdOf(p)))) {
                refreshFavoriteState()
            }
        }
    }

    fun attach(
        context: Context,
        player: Player,
        session: MediaSession?,
        favoriteStateListener: (() -> Unit)? = null,
    ) {
        playerRef?.get()?.removeListener(listener)
        clearRepush()
        appContextRef = WeakReference(context.applicationContext)
        playerRef = WeakReference(player)
        sessionRef = session?.let { WeakReference(it) }
        onFavoriteStateChanged = favoriteStateListener
        player.addListener(listener)
        lastLyricMediaId = player.currentMediaItem?.mediaId
        loadAndPublishLyrics()
        refreshFavoriteState()
        notifyMetadataChanged()
    }

    /** Wrap the ExoPlayer handed to MediaSession so its outgoing metadata always carries the heart rating. */
    fun wrapPlayer(player: Player): Player {
        if (player is WalkmanPlayerWrapper) return player
        synchronized(wrapperCache) {
            return wrapperCache[player] ?: WalkmanPlayerWrapper(player).also { wrapperCache[player] = it }
        }
    }

    fun unwrapPlayer(player: Player?): Player? =
        if (player is WalkmanPlayerWrapper) player.innerPlayer else player

    fun isLikedForItem(item: MediaItem?): Boolean {
        item ?: return false
        val id = PlaybackTrackIdentity.fromMediaItem(item)
        if (id != null) {
            val key = idKey(id)
            likedByKey[key]?.let { return it }
        }
        return item.mediaMetadata.extras?.getBoolean(PlaybackTrackIdentity.IsFavoriteExtra, false) == true
    }

    private fun trackKeyOf(item: MediaItem?, mediaId: String): String {
        val id = PlaybackTrackIdentity.fromMediaItem(item)
        if (id != null) return idKey(id)
        return "media:$mediaId"
    }

    private fun idKey(id: MusicResourceId): String = "${id.sourceId.value}:${id.value}"

    private fun itemMediaIdOf(p: Player): String = p.currentMediaItem?.mediaId.orEmpty()
    private fun mediaItemOrNull(p: Player): MediaItem? = p.currentMediaItem

    private fun notifyMetadataChanged() {
        handler.post {
            val list = synchronized(wrapperCache) { wrapperCache.values.toList() }
            for (w in list) w.dispatchMetadata()
        }
    }

    fun onControllerConnected(packageName: String) {
        if (packageName != WALKMAN_PACKAGE) return
        refreshFavoriteState(forceReloadNetease = true)
        notifyMetadataChanged()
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

    // --- Heart rating query & toggle (方案 A: follow each song's own source) ---

    fun onHeartRating(context: Context, rating: Rating): ListenableFuture<SessionResult> {
        val p = playerRef?.get() ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
        val item = p.currentMediaItem ?: return Futures.immediateFuture(SessionResult(SessionError.ERROR_INVALID_STATE))
        val identity = PlaybackTrackIdentity.fromMediaItem(item)
        if (identity == null) {
            Log.w(TAG, "Walkman heart ignored: unknown identity mediaId=${item.mediaId}")
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
        val key = idKey(identity)
        val appCtx = context.applicationContext
        Log.i(TAG, "Walkman onSetRating mediaId=${item.mediaId} key=$key rating=$rating cached=${likedByKey[key]}")

        scope.launch {
            // Resolve current state first if cache hasn't caught up yet (e.g. very early tap).
            val curLiked = likedByKey[key] ?: run {
                val q = queryFavoriteState(appCtx, item, identity)
                likedByKey[key] = q
                q
            }
            val desired = when {
                rating is HeartRating -> rating.isHeart()
                !rating.isRated -> false
                else -> !curLiked
            }
            if (desired == curLiked) {
                Log.i(TAG, "Walkman heart already in desired state $desired; toggling to ${!desired}")
            }
            val target = if (desired == curLiked) !curLiked else desired

            // Optimistic UI update so the heart flips immediately.
            likedByKey[key] = target
            updateNeteaseCacheOptimistic(identity, target)
            notifyMetadataChanged()
            runCatching { onFavoriteStateChanged?.invoke() }

            val ok = writeFavoriteState(appCtx, item, identity, target)
            if (!ok) {
                // Revert if the write failed and did not enter the offline queue.
                likedByKey[key] = curLiked
                updateNeteaseCacheOptimistic(identity, curLiked)
                notifyMetadataChanged()
                runCatching { onFavoriteStateChanged?.invoke() }
            }
        }
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    private fun updateNeteaseCacheOptimistic(identity: MusicResourceId, liked: Boolean) {
        if (identity.sourceId.builtIn != MusicSource.Netease) return
        val sid = identity.value.toLongOrNull() ?: return
        val cache = neteaseLikedIds ?: return
        if (liked) cache.add(sid) else cache.remove(sid)
    }

    fun refreshFavoriteState(forceReloadNetease: Boolean = false) {
        val ctx = appContextRef?.get() ?: return
        val p = playerRef?.get() ?: return
        val item = p.currentMediaItem ?: return
        val identity = PlaybackTrackIdentity.fromMediaItem(item) ?: return
        val key = idKey(identity)

        val staleNetease = identity.sourceId.builtIn == MusicSource.Netease &&
            System.currentTimeMillis() - neteaseIdsFetchedAt >= NETEASE_IDS_TTL_MS
        if (forceReloadNetease || !likedByKey.containsKey(key) || staleNetease) {
            if (!inFlightQueryKeys.add(key)) {
                if (forceReloadNetease && identity.sourceId.builtIn == MusicSource.Netease) {
                    // Allow a forced reload to bypass in-flight dedupe.
                    launchNeteaseForceQuery(ctx, item, identity, key)
                }
                return
            }
            scope.launch {
                try {
                    val liked = queryFavoriteState(ctx, item, identity, forceReloadNetease)
                    likedByKey[key] = liked
                    val cur = playerRef?.get()?.currentMediaItem
                    val curId = cur?.let { PlaybackTrackIdentity.fromMediaItem(it) }
                    if (curId != null && idKey(curId) == key) notifyMetadataChanged()
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    Log.w(TAG, "Walkman favorite query failed for $key", t)
                } finally {
                    inFlightQueryKeys.remove(key)
                }
            }
        }
    }

    private fun launchNeteaseForceQuery(ctx: Context, item: MediaItem, identity: MusicResourceId, key: String) {
        scope.launch {
            try {
                val liked = queryFavoriteState(ctx, item, identity, true)
                likedByKey[key] = liked
                notifyMetadataChanged()
            } catch (t: Throwable) {
                Log.w(TAG, "Walkman forced Netease query failed", t)
            }
        }
    }

    private suspend fun queryFavoriteState(
        ctx: Context,
        item: MediaItem,
        identity: MusicResourceId,
        forceReloadNetease: Boolean = false,
    ): Boolean {
        if (identity.sourceId.builtIn == MusicSource.Netease) {
            val songId = identity.value.toLongOrNull() ?: return false
            val ids = getNeteaseLikedIds(ctx, forceReloadNetease) ?: return false
            return songId in ids
        }
        val registry = withContext(Dispatchers.IO) {
            ProviderPlaybackRuntime.registryOrNull() ?: MeloXMusicProviders.create(ctx)
        }
        val rawProvider = registry[identity.sourceId]
        val provider = rawProvider as? FavoriteCapability
        if (provider == null || (identity.sourceId.builtIn == null &&
                rawProvider?.supports(com.lladlam.melox.core.music.provider.MusicCapability.Favorites) != true)) {
            return item.mediaMetadata.extras?.getBoolean(PlaybackTrackIdentity.IsFavoriteExtra, false) == true
        }
        if (provider is FavoriteStateCapability) {
            val track = buildTrackFromItem(item, identity)
            val q = withContext(Dispatchers.IO) {
                withTimeoutOrNull(FAV_QUERY_TIMEOUT_MS) { runCatching { provider.isFavorite(track) }.getOrNull() }
            }
            if (q != null) return q
        }
        return likedByKey[idKey(identity)]
            ?: item.mediaMetadata.extras?.getBoolean(PlaybackTrackIdentity.IsFavoriteExtra, false)
            ?: false
    }

    private suspend fun getNeteaseLikedIds(ctx: Context, forceReload: Boolean): Set<Long>? {
        val cookie = NeteaseSessionStore.readCookie(ctx)
        if (!NeteaseSessionStore.containsMusicU(cookie)) {
            Log.w(TAG, "Walkman Netease favorite skipped: MUSIC_U missing")
            return null
        }
        val now = System.currentTimeMillis()
        val cached = neteaseLikedIds
        if (!forceReload && cached != null && neteaseIdsCookie == cookie &&
            now - neteaseIdsFetchedAt < NETEASE_IDS_TTL_MS) {
            return cached
        }
        return neteaseIdsMutex.withLock {
            val again = neteaseLikedIds
            val now2 = System.currentTimeMillis()
            if (!forceReload && again != null && neteaseIdsCookie == cookie &&
                now2 - neteaseIdsFetchedAt < NETEASE_IDS_TTL_MS) {
                return@withLock again
            }
            withContext(Dispatchers.IO) {
                runCatching {
                    val cp: () -> String = { NeteaseSessionStore.readCookie(ctx) }
                    val userId = NeteaseSearchClient(cookieProvider = cp).accountProfile().userId
                    val ids = NeteaseLibraryClient(cookieProvider = cp).likedSongIdsBlocking(userId)
                    val set = ConcurrentHashMap.newKeySet<Long>().apply { addAll(ids) }
                    neteaseLikedIds = set
                    neteaseIdsCookie = cookie
                    neteaseIdsFetchedAt = System.currentTimeMillis()
                    set
                }.onFailure { Log.w(TAG, "Walkman failed to fetch Netease liked ids", it) }.getOrNull()
            }
        }
    }

    private suspend fun writeFavoriteState(
        ctx: Context,
        item: MediaItem,
        identity: MusicResourceId,
        target: Boolean,
    ): Boolean {
        return try {
            when {
                identity.sourceId.builtIn == MusicSource.Netease -> {
                    val songId = identity.value.toLongOrNull() ?: return false
                    val session = NeteaseSessionStore.readCookie(ctx)
                    if (!NeteaseSessionStore.containsMusicU(session)) return false
                    // submitAndWait awaits real write (retries + offline outbox + playlist trackIds double-write with imme:true).
                    val res = withContext(Dispatchers.IO) {
                        withTimeoutOrNull(25_000L) {
                            NeteaseFavoriteSync.submitAndWait(ctx, songId, target, session)
                        }
                    }
                    if (res == null) {
                        Log.w(TAG, "Walkman Netease like write timed out song=$songId")
                        false
                    } else {
                        if (res.isFailure) {
                            Log.w(TAG, "Walkman Netease like write failed song=$songId", res.exceptionOrNull())
                        }
                        res.isSuccess
                    }
                }
                else -> {
                    val registry = withContext(Dispatchers.IO) {
                        ProviderPlaybackRuntime.registryOrNull() ?: MeloXMusicProviders.create(ctx)
                    }
                    val capability = registry[identity.sourceId] as? FavoriteCapability ?: return false
                    val track = buildTrackFromItem(item, identity)
                    withContext(Dispatchers.IO) {
                        withTimeoutOrNull(20_000L) {
                            capability.setFavorite(track, target)
                            true
                        } ?: false
                    }
                }
            }.also { ok ->
                if (ok && MeloXUnifiedFavorites.enabled(ctx)) {
                    runCatching {
                        withContext(Dispatchers.IO) {
                            MeloXUnifiedFavorites.set(ctx, buildTrackFromItem(item, identity), target)
                        }
                    }
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w(TAG, "Walkman favorite write threw", t)
            false
        }
    }

        fun buildTrackFromItem(item: MediaItem, identity: MusicResourceId): MusicTrack {
            PlaybackTrackIdentity.restoredTrack(item)?.takeIf { it.id == identity }?.let { return it }
            val extras = item.mediaMetadata.extras
            val title = extras?.getString(PlaybackTrackIdentity.TitleExtra)
                ?.takeIf { it.isNotBlank() }
                ?: item.mediaMetadata.title?.toString().orEmpty()
            val artist = extras?.getString(PlaybackTrackIdentity.ArtistExtra)
                ?.takeIf { it.isNotBlank() }
                ?: item.mediaMetadata.artist?.toString().orEmpty()
            val album = extras?.getString(PlaybackTrackIdentity.AlbumExtra)
                ?.takeIf { it.isNotBlank() }
            val artwork = extras?.getString(PlaybackTrackIdentity.ArtworkExtra)
                ?.takeIf { it.isNotBlank() }
            val durationMs = extras?.getLong(PlaybackTrackIdentity.DurationMsExtra, 0L)
                ?.takeIf { it > 0L }
            return MusicTrack(
                id = identity,
                title = title.ifBlank { "未知歌曲" },
                artists = listOf(MusicArtistRef(name = artist.ifBlank { "未知歌手" })),
                artworkUrl = artwork,
                durationMs = durationMs,
                availability = TrackAvailability.Playable,
                providerMetadata = when (identity.sourceId.builtIn) {
                    MusicSource.Netease -> ProviderTrackMetadata.Netease(
                        numericId = identity.value.toLongOrNull() ?: 0L,
                    )
                    MusicSource.QQMusic -> ProviderTrackMetadata.QQMusic(songMid = identity.value)
                    MusicSource.Kugou -> ProviderTrackMetadata.Kugou(hash = identity.value)
                    MusicSource.Kuwo -> ProviderTrackMetadata.Kuwo(mid = identity.value.toLongOrNull() ?: 0L)
                    MusicSource.AppleMusic -> ProviderTrackMetadata.AppleMusic(
                        catalogId = identity.value,
                        storefront = "us",
                    )
                    MusicSource.Bilibili -> com.lladlam.melox.core.provider.bilibili.BilibiliProvider
                        .parseIdentity(identity.value)
                        ?.let { (bvid, cid) -> ProviderTrackMetadata.Bilibili(bvid, cid) }
                        ?: ProviderTrackMetadata.Empty
                    MusicSource.Spotify -> ProviderTrackMetadata.Spotify(trackId = identity.value)
                    MusicSource.YouTubeMusic -> ProviderTrackMetadata.YouTube(videoId = identity.value)
                    MusicSource.Local -> ProviderTrackMetadata.Local(
                        contentUri = item.localConfiguration?.uri?.getQueryParameter("localContentUri").orEmpty(),
                        fileKey = identity.value,
                    )
                    MusicSource.Jellyfin -> ProviderTrackMetadata.Empty
                    MusicSource.Qishui -> ProviderTrackMetadata.Empty
                    MusicSource.KugouLite -> ProviderTrackMetadata.Kugou(hash = identity.value)
                    null -> ProviderTrackMetadata.Empty
                },
            )
        }

    @androidx.media3.common.util.UnstableApi
    private class WalkmanPlayerWrapper(val innerPlayer: Player) : ForwardingPlayer(innerPlayer) {
        private val extraListeners = CopyOnWriteArrayList<Player.Listener>()

        override fun addListener(listener: Player.Listener) {
            super.addListener(listener)
            extraListeners.addIfAbsent(listener)
        }

        override fun removeListener(listener: Player.Listener) {
            super.removeListener(listener)
            extraListeners.remove(listener)
        }

        override fun getMediaMetadata(): MediaMetadata {
            return VivoWalkmanMetadataBridge.decorateForWalkman(super.getMediaMetadata(), innerPlayer)
        }

        fun dispatchMetadata() {
            val meta = mediaMetadata
            val ls = extraListeners.toList()
            for (l in ls) {
                runCatching { l.onMediaMetadataChanged(meta) }
            }
        }
    }

    private fun decorateForWalkman(base: MediaMetadata, p: Player): MediaMetadata {
        val item = p.currentMediaItem
        val mediaId = item?.mediaId.orEmpty()
        val extras = Bundle(base.extras ?: Bundle())
        extras.putLong(KEY_SUPPORT_EVENT, SUPPORT_EVENT_VALUE)
        extras.putLong(KEY_LOOP_MODE, loopModeCode(p).toLong())
        val identity = item?.let { PlaybackTrackIdentity.fromMediaItem(it) }
        val key = if (identity != null) idKey(identity) else "media:$mediaId"
        val liked = likedByKey[key]
            ?: extras.getBoolean(PlaybackTrackIdentity.IsFavoriteExtra, false)
        extras.putBoolean(PlaybackTrackIdentity.IsFavoriteExtra, liked)
        return base.buildUpon()
            .setOverallRating(HeartRating(liked))
            .setExtras(extras)
            .build()
    }
}
