package `in`.ahmedabad.brtsannounce.audio

import android.content.Context
import android.media.AudioAttributes as PlatformAudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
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
 * Uses zero device text-to-speech. Multi-part phrases
 * ("Janmarg station, X. Next Janmarg station, Y.") are stitched seamlessly via
 * ExoPlayer playlist items.
 *
 * Audio focus is managed directly via [AudioManager] with
 * [AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK] because Media3's automatic
 * AudioFocusManager only supports USAGE_MEDIA and USAGE_GAME, not
 * USAGE_ASSISTANCE_NAVIGATION_GUIDANCE.
 */
class ClipAnnouncementPlayer(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val queue = ConcurrentLinkedQueue<QueuedPlayback>()
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var player: ExoPlayer? = null
    private var isPlayingSequence = false
    private var hasAudioFocus = false
    private var onSpokenListener: ((AnnouncementEvent) -> Unit)? = null

    private val audioFocusRequest: AudioFocusRequest by lazy {
        val platformAttrs = PlatformAudioAttributes.Builder()
            .setUsage(PlatformAudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .setContentType(PlatformAudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(platformAttrs)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener({ focusChange ->
                if (focusChange == AudioManager.AUDIOFOCUS_LOSS ||
                    focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                ) {
                    hasAudioFocus = false
                    player?.volume = 0.2f
                } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
                    hasAudioFocus = true
                    player?.volume = 1.0f
                }
            }, mainHandler)
            .build()
    }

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
            abandonAudioFocus()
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
            // Manage focus manually via AudioManager because Media3 rejects automatic
            // audio focus for USAGE_ASSISTANCE_NAVIGATION_GUIDANCE.
            .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ false)
            .setHandleAudioBecomingNoisy(false)
            .build()
            .apply {
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_ENDED) {
                            isPlayingSequence = false
                            if (queue.isEmpty()) {
                                abandonAudioFocus()
                                releaseWakeLock()
                            } else {
                                playNextIfIdle()
                            }
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        Log.e(TAG, "ExoPlayer error while playing announcement clip", error)
                        isPlayingSequence = false
                        if (queue.isEmpty()) {
                            abandonAudioFocus()
                            releaseWakeLock()
                        } else {
                            playNextIfIdle()
                        }
                    }
                })
                player = this
            }
    }

    private fun playNextIfIdle() {
        if (isPlayingSequence) return
        val next = queue.poll() ?: run {
            abandonAudioFocus()
            releaseWakeLock()
            return
        }

        isPlayingSequence = true
        acquireWakeLock()
        requestAudioFocus()

        val exo = ensurePlayer()
        exo.volume = 1.0f
        val items = next.assetPaths.map { path ->
            MediaItem.fromUri(Uri.parse("asset:///$path"))
        }
        exo.setMediaItems(items, /* resetPosition = */ true)
        exo.prepare()
        exo.playWhenReady = true
        onSpokenListener?.invoke(next.event)
    }

    private fun requestAudioFocus() {
        if (hasAudioFocus) return
        try {
            val result = audioManager.requestAudioFocus(audioFocusRequest)
            hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } catch (e: Exception) {
            Log.w(TAG, "Could not request transient audio focus", e)
        }
    }

    private fun abandonAudioFocus() {
        if (!hasAudioFocus) return
        try {
            audioManager.abandonAudioFocusRequest(audioFocusRequest)
        } catch (e: Exception) {
            Log.w(TAG, "Could not abandon audio focus", e)
        } finally {
            hasAudioFocus = false
        }
    }

    private fun resolveAssetPaths(event: AnnouncementEvent): List<String> {
        return when (event) {
            is AnnouncementEvent.Approach -> resolveApproach(event.audioSlug, event.agency)
            is AnnouncementEvent.Arrival -> resolveArrival(event.audioSlug, event.agency)
            is AnnouncementEvent.NearestChanged -> {
                resolveArrival(event.currentAudioSlug, event.agency) +
                    listOf("audio/common/pause.ogg") +
                    resolveApproach(event.nextAudioSlug, event.agency)
            }
        }
    }

    private fun resolveArrival(slug: String, agency: String): List<String> {
        val brtPath = "audio/arrival/$slug.ogg"
        if (agency == `in`.ahmedabad.brtsannounce.data.BrtsStop.AGENCY_AMTS) {
            val namePath = "audio/name/$slug.ogg"
            // For the 52 shared BRT+AMTS stop names, no duplicate name clip is generated —
            // reuse the existing BRTS arrival clip directly.
            if (assetExists(namePath) && assetExists(AMTS_ARRIVAL_PREFIX)) {
                return listOf(AMTS_ARRIVAL_PREFIX, namePath)
            }
            if (assetExists(brtPath)) return listOf(brtPath)
            return listOf(namePath)
        }
        if (assetExists(brtPath)) return listOf(brtPath)
        val namePath = "audio/name/$slug.ogg"
        if (assetExists(namePath) && assetExists(AMTS_ARRIVAL_PREFIX)) {
            return listOf(AMTS_ARRIVAL_PREFIX, namePath)
        }
        return listOf(brtPath)
    }

    private fun resolveApproach(slug: String, agency: String): List<String> {
        val brtPath = "audio/approach/$slug.ogg"
        if (agency == `in`.ahmedabad.brtsannounce.data.BrtsStop.AGENCY_AMTS) {
            val namePath = "audio/name/$slug.ogg"
            if (assetExists(namePath) && assetExists(AMTS_APPROACH_PREFIX)) {
                return listOf(AMTS_APPROACH_PREFIX, namePath)
            }
            if (assetExists(brtPath)) return listOf(brtPath)
            return listOf(namePath)
        }
        if (assetExists(brtPath)) return listOf(brtPath)
        val namePath = "audio/name/$slug.ogg"
        if (assetExists(namePath) && assetExists(AMTS_APPROACH_PREFIX)) {
            return listOf(AMTS_APPROACH_PREFIX, namePath)
        }
        return listOf(brtPath)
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
        private const val AMTS_ARRIVAL_PREFIX = "audio/common/amts_arrival.ogg"
        private const val AMTS_APPROACH_PREFIX = "audio/common/amts_approach.ogg"
    }
}
