package com.music.spotui.di

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.music.spotui.data.local.LocalTrack
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Stages a single muted, focus-free ExoPlayer while Spotify keeps playing so Spotify-first
 * handoff promotes an already-buffered stream and fades it in without a dead-air pause.
 */
internal object LocalHandoffDeck {
    const val PREBUFFER_TIMEOUT_MS = 1_500L
    const val RAMP_MS = 140L
    const val SEEK_TOLERANCE_MS = 250L

    private var deck: ExoPlayer? = null
    private var mediaId: String? = null
    private var listener: Player.Listener? = null
    private var ramp: Runnable? = null

    fun release(handler: Handler) {
        val cleanup = Runnable {
            ramp?.let(handler::removeCallbacks)
            ramp = null
            val current = deck
            listener?.let { l -> current?.removeListener(l) }
            listener = null
            deck = null
            mediaId = null
            if (current != null) {
                current.stop()
                current.release()
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) cleanup.run()
        else handler.post(cleanup)
    }

    suspend fun prebuffer(
        handler: Handler,
        trackId: String,
        timeoutMs: Long = PREBUFFER_TIMEOUT_MS,
        createDeck: () -> ExoPlayer,
        prepareDeck: (ExoPlayer) -> Unit,
        log: (String) -> Unit,
    ): Boolean {
        val ready = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Boolean> { cont ->
                var staged: ExoPlayer? = null
                handler.post {
                    if (!cont.isActive) return@post
                    release(handler)
                    val d = createDeck()
                    staged = d
                    deck = d
                    mediaId = trackId
                    d.playWhenReady = false
                    val l = object : Player.Listener {
                        override fun onPlaybackStateChanged(state: Int) {
                            if (deck !== d) return
                            if (state == Player.STATE_READY) {
                                d.removeListener(this)
                                listener = null
                                log("handoff prebuffer ready at ${d.currentPosition} ms")
                                if (cont.isActive) cont.resumeWith(Result.success(true))
                            }
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            if (deck !== d) return
                            log("handoff prebuffer failed: ${error.errorCodeName}")
                            release(handler)
                            if (cont.isActive) cont.resumeWith(Result.success(false))
                        }
                    }
                    listener = l
                    d.addListener(l)
                    prepareDeck(d)
                }
                cont.invokeOnCancellation {
                    handler.post {
                        val d = staged
                        if (d != null && deck === d) release(handler)
                    }
                }
            }
        }
        return ready == true
    }

    fun takeReady(handler: Handler, trackId: String): ExoPlayer? {
        ramp?.let(handler::removeCallbacks)
        ramp = null
        val d = deck ?: return null
        if (mediaId != trackId || d.playbackState != Player.STATE_READY) {
            release(handler)
            return null
        }
        listener?.let(d::removeListener)
        listener = null
        deck = null
        mediaId = null
        return d
    }

    fun startRamp(
        handler: Handler,
        isCurrent: () -> Boolean,
        setMixGain: (Float) -> Unit,
    ) {
        ramp?.let(handler::removeCallbacks)
        setMixGain(0f)
        val startedAt = SystemClock.elapsedRealtime()
        val step = object : Runnable {
            override fun run() {
                if (!isCurrent()) {
                    ramp = null
                    return
                }
                val t = ((SystemClock.elapsedRealtime() - startedAt).toFloat() / RAMP_MS).coerceIn(0f, 1f)
                setMixGain(CrossfadeRamp.incomingGain(t))
                if (t < 1f) handler.postDelayed(this, 16L)
                else {
                    setMixGain(1f)
                    ramp = null
                }
            }
        }
        ramp = step
        handler.postDelayed(step, 16L)
    }

    /** Promotes a prebuffered deck into the active player, or falls back to cold playback. */
    fun promote(
        handler: Handler,
        list: List<LocalTrack>,
        index: Int,
        shuffle: Boolean,
        context: String?,
        contextUri: String,
        startMs: Long,
        continues: Boolean,
        isOnline: () -> Boolean,
        withRemoteQueue: (List<LocalTrack>, Int) -> Pair<List<LocalTrack>, List<LocalTrack>>,
        fallbackPlay: () -> Unit,
        attach: (warm: ExoPlayer, all: List<LocalTrack>, start: Int) -> Unit,
        buildItem: (LocalTrack) -> androidx.media3.common.MediaItem,
        configure: (warm: ExoPlayer) -> Unit,
        isCurrent: (ExoPlayer) -> Boolean,
        setMixGain: (ExoPlayer, Float) -> Unit,
        afterStart: (ExoPlayer, Long) -> Unit,
    ) {
        val start = if (list.isEmpty()) 0 else index.coerceIn(0, list.lastIndex)
        val warm = if (list.isEmpty()) null else takeReady(handler, list[start].id.toString())
        val (all, remote) = if (
            warm == null ||
            shuffle ||
            list.singleOrNull()?.isRadio == true ||
            !isOnline()
        ) {
            list to emptyList()
        } else {
            withRemoteQueue(list, start)
        }
        if (warm == null || list.isEmpty() || shuffle || remote.isNotEmpty()) {
            warm?.let {
                it.stop()
                it.release()
            }
            fallbackPlay()
            return
        }
        attach(warm, all, start)
        val items = all.map(buildItem)
        if (start > 0) warm.addMediaItems(0, items.subList(0, start))
        if (start + 1 < items.size) warm.addMediaItems(items.subList(start + 1, items.size))
        warm.shuffleModeEnabled = false
        configure(warm)
        val target = startMs.coerceAtLeast(0L)
        if (kotlin.math.abs(warm.currentPosition - target) > SEEK_TOLERANCE_MS) {
            warm.seekTo(target)
        }
        startRamp(handler, { isCurrent(warm) }) { setMixGain(warm, it) }
        warm.play()
        afterStart(warm, target)
    }
}
