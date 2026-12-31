package `in`.ahmedabad.brtsannounce.audio

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import `in`.ahmedabad.brtsannounce.engine.AnnouncementEvent
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Plays pre-recorded Hindi Ogg Opus (24 kbps, mono) clips bundled in APK assets/.
 *
 * Uses zero device text-to-speech. Multi-part phrases ("Abhi Y, agla Z") are stitched
 * seamlessly via ExoPlayer playlist items with automatic audio-focus ducking.
 */
class ClipAnnouncementPlayer(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val queue = ConcurrentLinkedQueue<QueuedPlayback>()

    private var player: ExoPlayer? = null
    private var isPlayingSequence = false
    private var onSpokenListener: ((AnnouncementEvent) -> Unit)? = null

    private val wakeLock: PowerManager.WakeLock by lazy {
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
        pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "brtsannounce:AudioWakeLock").apply {
            setReferenceCounted(false)
        }
    }

    private data class QueuedPlayback(
        val event: AnnouncementEvent,
        val assetPaths: List<String>
    )

    fun setOnSpokenListener(listener: ((AnnouncementEvent) -> Unit)?) {
        onSpokenListener = listener
    }

    fun enqueue(event: AnnouncementEvent) {
        val paths = resolveAssetPaths(event)
        if (paths.isEmpty()) {
            Log.w(TAG, "No bundled audio clips found for event: ${event.displayText}")
            return
        }

        // Verify all referenced asset files exist before handing them to ExoPlayer
        if (paths.any { !assetExists(it) }) {
            Log.w(TAG, "Missing one or more audio assets for event: ${event.displayText} -> $paths")
            return
        }

        // Drop lower-priority stale events if a higher-priority Arrival arrives
        if (event is AnnouncementEvent.Arrival) {
            queue.removeAll { it.event.priority < event.priority }
        } else if (queue.size >= MAX_QUEUE_SIZE) {
            queue.poll()
        }

        queue.add(QueuedPlayback(event, paths))
        mainHandler.post { playNextIfIdle() }
    }

    /**
     * Immediately replaces the queue and speaks [event] (used by Repeat / Announce current stop).
     */
    fun playNow(event: AnnouncementEvent) {
        queue.clear()
        val paths = resolveAssetPaths(event)
        if (paths.isEmpty() || paths.any { !assetExists(it) }) {
            Log.w(TAG, "Cannot playNow — missing audio assets for ${event.displayText}")
            return
        }
        queue.add(QueuedPlayback(event, paths))
        mainHandler.post {
            isPlayingSequence = false
            player?.stop()
            player?.clearMediaItems()
            playNextIfIdle()
        }
    }

    fun release() {
        queue.clear()
        mainHandler.post {
            isPlayingSequence = false
            player?.release()
            player = null
            releaseWakeLock()
        }
    }

    @OptIn(UnstableApi::class)
    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .build()

        return ExoPlayer.Builder(appContext)
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(false)
            .build()
            .apply {
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) {
                            isPlayingSequence = false
                            releaseWakeLock()
                            playNextIfIdle()
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        Log.e(TAG, "ExoPlayer error while playing announcement clip", error)
                        isPlayingSequence = false
                        releaseWakeLock()
                        playNextIfIdle()
                    }
                })
                player = this
            }
    }

    private fun playNextIfIdle() {
        if (isPlayingSequence) return
        val next = queue.poll() ?: run {
            releaseWakeLock()
            return
        }

        isPlayingSequence = true
        acquireWakeLock()

        val exo = ensurePlayer()
        val items = next.assetPaths.map { path ->
            MediaItem.fromUri(Uri.parse("asset:///$path"))
        }
        exo.setMediaItems(items, /* resetPosition = */ true)
        exo.prepare()
        exo.playWhenReady = true
        onSpokenListener?.invoke(next.event)
    }

    private fun resolveAssetPaths(event: AnnouncementEvent): List<String> {
        return when (event) {
            is AnnouncementEvent.Approach -> listOf("audio/approach/${event.audioSlug}.ogg")
            is AnnouncementEvent.Arrival -> listOf("audio/arrival/${event.audioSlug}.ogg")
            is AnnouncementEvent.NearestChanged -> listOf(
                "audio/common/abhi.ogg",
                "audio/name/${event.currentAudioSlug}.ogg",
                "audio/common/pause.ogg",
                "audio/common/agla.ogg",
                "audio/name/${event.nextAudioSlug}.ogg"
            )
        }
    }

    private fun assetExists(path: String): Boolean {
        return try {
            appContext.assets.open(path).use { true }
        } catch (_: Exception) {
            false
        }
    }

    private fun acquireWakeLock() {
        try {
            if (!wakeLock.isHeld) {
                wakeLock.acquire(MAX_PLAYBACK_WAKELOCK_MS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire wake lock", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock.isHeld) {
                wakeLock.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not release wake lock", e)
        }
    }

    companion object {
        private const val TAG = "ClipAnnouncementPlayer"
        private const val MAX_QUEUE_SIZE = 3
        private const val MAX_PLAYBACK_WAKELOCK_MS = 15_000L
    }
}
