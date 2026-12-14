package com.hpplay.media

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.hpplay.iap2.message.Iap2MediaRemoteCommand
import com.hpplay.iap2.message.Iap2NowPlayingState
import com.hpplay.iap2.message.Iap2PlaybackStatus

internal data class CarPlayMediaSnapshot(
    val nowPlaying: Iap2NowPlayingState? = null,
    val controlsAvailable: Boolean = false,
    val artwork: CarPlayArtwork? = null,
)

internal class CarPlayArtwork(
    val fileTransferId: Int,
    val data: ByteArray,
)

/** Process-local seam between the iAP2 owner and the lifecycle-owned Media3 service. */
internal object CarPlayMediaSessionBridge {
    private var owner: Any? = null
    private var commandSink: ((Iap2MediaRemoteCommand) -> Boolean)? = null
    /** Absorbs duplicate presses and holds a press until the phone's media session is live. */
    private val commandGate = MediaCommandGate()
    private var snapshot = CarPlayMediaSnapshot()
    private var cachedArtwork: CarPlayArtwork? = null
    private var observer: ((CarPlayMediaSnapshot) -> Unit)? = null

    fun attach(
        context: Context,
        owner: Any,
        commandSink: (Iap2MediaRemoteCommand) -> Boolean,
    ) {
        val update = synchronized(this) {
            this.owner = owner
            this.commandSink = commandSink
            commandGate.clear()
            snapshot = CarPlayMediaSnapshot()
            cachedArtwork = null
            observer to snapshot
        }
        update.first?.invoke(update.second)
        context.applicationContext.startService(
            Intent(context.applicationContext, CarPlayMediaSessionService::class.java),
        )
    }

    fun detach(context: Context, owner: Any) {
        val update = synchronized(this) {
            if (this.owner !== owner) return
            this.owner = null
            commandSink = null
            commandGate.clear()
            snapshot = CarPlayMediaSnapshot()
            cachedArtwork = null
            observer to snapshot
        }
        update.first?.invoke(update.second)
        context.applicationContext.stopService(
            Intent(context.applicationContext, CarPlayMediaSessionService::class.java),
        )
    }

    fun publish(owner: Any, nowPlaying: Iap2NowPlayingState) = update(owner) {
        if (it.nowPlaying?.artworkFileTransferId != nowPlaying.artworkFileTransferId) {
            cachedArtwork = null
        }
        it.copy(
            nowPlaying = nowPlaying,
            artwork = cachedArtwork?.takeIf {
                artwork -> artwork.fileTransferId == nowPlaying.artworkFileTransferId
            },
        )
    }

    fun publishArtwork(owner: Any, fileTransferId: Int, data: ByteArray) = update(owner) {
        if (it.nowPlaying?.artworkFileTransferId != fileTransferId ||
            cachedArtwork?.fileTransferId == fileTransferId
        ) {
            return@update it
        }
        val artwork = CarPlayArtwork(fileTransferId, data)
        cachedArtwork = artwork
        it.copy(artwork = artwork)
    }

    fun hasArtwork(owner: Any, fileTransferId: Int): Boolean = synchronized(this) {
        this.owner === owner &&
            snapshot.nowPlaying?.artworkFileTransferId == fileTransferId &&
            cachedArtwork?.fileTransferId == fileTransferId
    }

    fun setControlsAvailable(owner: Any, available: Boolean) {
        update(owner) { it.copy(controlsAvailable = available) }
        // The phone just opened its media-remote session: replay a press that arrived too early.
        if (available) flushHeldCommand()
    }

    fun observe(observer: ((CarPlayMediaSnapshot) -> Unit)?) {
        val initial = synchronized(this) {
            this.observer = observer
            snapshot
        }
        observer?.invoke(initial)
    }

    fun send(command: Iap2MediaRemoteCommand): Boolean = synchronized(this) {
        val now = System.currentTimeMillis()
        // A second identical press moments later is the same wheel press arriving twice, not a
        // deliberate double tap: report success so the caller does not treat it as a failure.
        if (!commandGate.accept(command, now)) return@synchronized true
        val sink = commandSink
        if (sink != null && sink(command)) return@synchronized true
        commandGate.hold(command, now)
        false
    }

    /** Playback state last reported by the phone; false before anything has been reported. */
    fun isPlaybackActive(): Boolean = synchronized(this) {
        when (snapshot.nowPlaying?.status) {
            Iap2PlaybackStatus.PLAYING,
            Iap2PlaybackStatus.SEEKING_FORWARD,
            Iap2PlaybackStatus.SEEKING_BACKWARD,
            -> true
            else -> false
        }
    }

    private fun flushHeldCommand() {
        synchronized(this) {
            val now = System.currentTimeMillis()
            val command = commandGate.takeHeld(now) ?: return
            val sink = commandSink ?: return
            if (!sink(command)) commandGate.hold(command, now)
        }
    }

    private inline fun update(owner: Any, transform: (CarPlayMediaSnapshot) -> CarPlayMediaSnapshot) {
        val update = synchronized(this) {
            if (this.owner !== owner) return
            val next = transform(snapshot)
            if (next == snapshot) return
            snapshot = next
            observer to next
        }
        update.first?.invoke(update.second)
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class CarPlayMediaSessionService : MediaSessionService() {
    private lateinit var player: CarPlayRemotePlayer
    private lateinit var session: MediaSession
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Some head units turn a wheel press into an `ACTION_MEDIA_BUTTON` broadcast instead of a key
     * event on the focused window. The media session only sees those while this process is the
     * system's chosen media client, so the broadcast is caught here as well: it keeps working while
     * our UI is in the background, which the window path cannot do.
     */
    private val mediaButtonReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_MEDIA_BUTTON) return
            @Suppress("DEPRECATION")
            val event = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT) as? KeyEvent ?: return
            if (CarPlayMediaKeys.handleKeyEvent(event, source = "broadcast")) {
                Log.i(TAG, "media button via broadcast key=${KeyEvent.keyCodeToString(event.keyCode)}")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        player = CarPlayRemotePlayer(Looper.getMainLooper(), CarPlayMediaSessionBridge::send)
        session = MediaSession.Builder(this, player).build()
        addSession(session)
        setShowNotificationForIdlePlayer(SHOW_NOTIFICATION_FOR_IDLE_PLAYER_ALWAYS)
        CarPlayMediaSessionBridge.observe { snapshot ->
            mainHandler.post { player.update(snapshot) }
        }
        runCatching {
            val filter = IntentFilter(Intent.ACTION_MEDIA_BUTTON)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(mediaButtonReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(mediaButtonReceiver, filter)
            }
        }.onFailure { Log.w(TAG, "media button receiver unavailable", it) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = session

    private companion object {
        const val TAG = "CarPlayMediaSession"
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(mediaButtonReceiver) }
        CarPlayMediaSessionBridge.observe(null)
        player.release()
        session.release()
        super.onDestroy()
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class CarPlayRemotePlayer(
    looper: Looper,
    private val send: (Iap2MediaRemoteCommand) -> Boolean,
) : SimpleBasePlayer(looper) {
    private data class MetadataKey(
        val title: String?,
        val artist: String?,
        val album: String?,
        val durationMillis: Long?,
        val queueIndex: Long?,
        val queueCount: Long?,
        val artwork: CarPlayArtwork?,
    )

    private var snapshot = CarPlayMediaSnapshot()
    private var metadataKey: MetadataKey? = null
    private var playlist: List<MediaItemData>? = null

    fun update(snapshot: CarPlayMediaSnapshot) {
        verifyApplicationThread()
        if (snapshot == this.snapshot) return
        this.snapshot = snapshot
        if (snapshot.nowPlaying == null) {
            metadataKey = null
            playlist = null
        }
        invalidateState()
    }

    override fun getState(): State {
        val nowPlaying = snapshot.nowPlaying
        val commands = Player.Commands.Builder()
            .addAllReadOnlyCommands()
            // Advertised unconditionally. Gating them on the phone's media-remote session meant a
            // wheel press did nothing at all until a music app had reported a track, which is what
            // made the buttons feel intermittently dead; a press that cannot be delivered yet is
            // held by the bridge instead of being dropped.
            .add(Player.COMMAND_PLAY_PAUSE)
            .add(Player.COMMAND_SEEK_TO_NEXT)
            .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
            .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
            .build()
        // READY with a placeholder item even before the phone reports anything. A session that sits
        // in IDLE answers the wheel's play press with prepare() instead of play() (which is why the
        // user still had to start playback by hand), and has no playlist for previous/next to act on.
        val state = State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(
                nowPlaying?.status.isPlaybackActive() ?: false,
                Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE,
            )
            .setPlaybackState(Player.STATE_READY)
            // Internal sentinels keep standard previous/next commands callable around the current item.
            .setPlaylist(playlist(nowPlaying, snapshot.artwork))
            .setCurrentMediaItemIndex(1)
        if (nowPlaying != null) {
            state.setContentPositionMs(
                PositionSupplier.getExtrapolating(
                    nowPlaying.currentPositionMillis(),
                    if (nowPlaying.status == Iap2PlaybackStatus.PLAYING) 1f else 0f,
                ),
            )
        }
        return runCatching { state.build() }.getOrElse { error ->
            // A state Media3 refuses must not take the session down: without a session the wheel has
            // nothing to talk to at all, so fall back to the plain shape and say so in the log.
            Log.w(TAG, "media state rejected, falling back to an idle session", error)
            State.Builder()
                .setAvailableCommands(commands)
                .setPlaybackState(Player.STATE_IDLE)
                .build()
        }
    }

    override fun getPlaceholderState(suggestedPlaceholderState: State): State = state

    /**
     * From IDLE the media session answers a play press with prepare() rather than play(), so the
     * command has to be forwarded here as well; otherwise the press is silently swallowed.
     */
    override fun handlePrepare(): ListenableFuture<*> {
        send(Iap2MediaRemoteCommand.PLAY)
        return Futures.immediateVoidFuture()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady != snapshot.nowPlaying?.status.isPlaybackActive()) {
            send(if (playWhenReady) Iap2MediaRemoteCommand.PLAY else Iap2MediaRemoteCommand.PAUSE)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(
        mediaItemIndex: Int,
        positionMs: Long,
        seekCommand: Int,
    ): ListenableFuture<*> {
        when (seekCommand) {
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            -> send(Iap2MediaRemoteCommand.NEXT)

            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            -> send(Iap2MediaRemoteCommand.PREVIOUS)
        }
        return Futures.immediateVoidFuture()
    }

    private fun playlist(
        nowPlaying: Iap2NowPlayingState?,
        artwork: CarPlayArtwork?,
    ): List<MediaItemData> {
        val nextKey = MetadataKey(
            title = nowPlaying?.title ?: nowPlaying?.appName,
            artist = nowPlaying?.artist,
            album = nowPlaying?.album,
            durationMillis = nowPlaying?.durationMillis,
            queueIndex = nowPlaying?.queueIndex,
            queueCount = nowPlaying?.queueCount,
            artwork = artwork,
        )
        playlist?.takeIf { metadataKey == nextKey }?.let { return it }

        val metadata = nowPlaying?.toMediaMetadata(artwork) ?: placeholderMetadata()
        val mediaItem = MediaItem.Builder()
            .setMediaId(MEDIA_ID)
            .setMediaMetadata(metadata)
            .build()
        val itemData = MediaItemData.Builder(MEDIA_ID)
            .setMediaItem(mediaItem)
            .setMediaMetadata(metadata)
            .setDurationUs(nowPlaying?.durationMillis?.times(1_000) ?: C.TIME_UNSET)
            .build()
        return listOf(
            itemData.buildUpon().setUid(PREVIOUS_UID).build(),
            itemData,
            itemData.buildUpon().setUid(NEXT_UID).build(),
        ).also {
            metadataKey = nextKey
            playlist = it
        }
    }

    /** What the session shows until the phone reports a track; it exists so commands have a target. */
    private fun placeholderMetadata(): MediaMetadata =
        MediaMetadata.Builder()
            .setTitle(PLACEHOLDER_TITLE)
            .setIsPlayable(true)
            .build()

    private fun Iap2NowPlayingState.toMediaMetadata(artwork: CarPlayArtwork?): MediaMetadata =
        MediaMetadata.Builder()
            .setTitle(title ?: appName)
            .setArtist(artist)
            .setAlbumTitle(album)
            .setDurationMs(durationMillis)
            .setTrackNumber(queueIndex?.let { (it + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() })
            .setTotalTrackCount(queueCount?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt())
            .setIsPlayable(true)
            .apply {
                if (artwork != null && artwork.data.isNotEmpty()) {
                    setArtworkData(artwork.data, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
                }
            }
            .build()

    private fun Iap2NowPlayingState.currentPositionMillis(): Long {
        val extrapolated = if (status == Iap2PlaybackStatus.PLAYING && positionUpdateRealtimeMillis > 0) {
            elapsedMillis + (System.nanoTime() / 1_000_000L - positionUpdateRealtimeMillis).coerceAtLeast(0)
        } else {
            elapsedMillis
        }
        return durationMillis?.let { extrapolated.coerceAtMost(it) } ?: extrapolated
    }

    private fun Iap2PlaybackStatus?.isPlaybackActive(): Boolean =
        this == Iap2PlaybackStatus.PLAYING ||
            this == Iap2PlaybackStatus.SEEKING_FORWARD ||
            this == Iap2PlaybackStatus.SEEKING_BACKWARD

    private companion object {
        const val TAG = "CarPlayRemotePlayer"
        const val MEDIA_ID = "carplay-now-playing"
        const val PLACEHOLDER_TITLE = "CarPlay"
        const val PREVIOUS_UID = "carplay-previous"
        const val NEXT_UID = "carplay-next"
    }
}

/**
 * Media transport entry point for the head unit's own buttons (steering wheel, panel keys).
 *
 * The head unit reaches us through three different channels and all of them end up here:
 * the focused window's key events (forwarded by the host activity), the media session's own
 * transport commands, and an `ACTION_MEDIA_BUTTON` broadcast (caught by the session service, which
 * is what still works while our UI is in the background). Keeping the key mapping in one place is
 * also what stops the channels from disagreeing about what "next" means.
 */
object CarPlayMediaKeys {
    private const val TAG = "CarPlayMediaKeys"

    /** True when [keyCode] is a transport button we take over; the release edge is swallowed too. */
    fun handlesKeyCode(keyCode: Int): Boolean = commandForKeyCode(keyCode) != null

    /**
     * Translate one key event into an iAP2 media command.
     *
     * Only the press edge with no auto-repeat produces a command: holding a wheel button would
     * otherwise skip through the whole playlist. Returns true when this was a transport press.
     */
    fun handleKeyEvent(event: KeyEvent, source: String = "window"): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return false
        val command = commandForKeyCode(event.keyCode) ?: return false
        val sent = when (command) {
            Command.PLAY -> play()
            Command.PAUSE -> pause()
            Command.PLAY_PAUSE -> playPause()
            Command.NEXT -> next()
            Command.PREVIOUS -> previous()
        }
        Log.i(
            TAG,
            "steering key=$source/${KeyEvent.keyCodeToString(event.keyCode)} sent=$sent " +
                "playing=${CarPlayMediaSessionBridge.isPlaybackActive()}",
        )
        return true
    }

    fun next(): Boolean = CarPlayMediaSessionBridge.send(Iap2MediaRemoteCommand.NEXT)

    fun previous(): Boolean = CarPlayMediaSessionBridge.send(Iap2MediaRemoteCommand.PREVIOUS)

    fun play(): Boolean = CarPlayMediaSessionBridge.send(Iap2MediaRemoteCommand.PLAY)

    fun pause(): Boolean = CarPlayMediaSessionBridge.send(Iap2MediaRemoteCommand.PAUSE)

    /**
     * A single play/pause key. The HID descriptor exposes separate Play and Pause bits, so the
     * key has to be resolved against the playback state the phone last reported.
     */
    fun playPause(): Boolean =
        if (CarPlayMediaSessionBridge.isPlaybackActive()) pause() else play()

    private enum class Command { PLAY, PAUSE, PLAY_PAUSE, NEXT, PREVIOUS }

    private fun commandForKeyCode(keyCode: Int): Command? = when (keyCode) {
        KeyEvent.KEYCODE_MEDIA_NEXT,
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
        KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD,
        KeyEvent.KEYCODE_MEDIA_STEP_FORWARD,
        -> Command.NEXT

        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        KeyEvent.KEYCODE_MEDIA_REWIND,
        KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD,
        KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD,
        -> Command.PREVIOUS

        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_HEADSETHOOK,
        -> Command.PLAY_PAUSE

        KeyEvent.KEYCODE_MEDIA_PLAY -> Command.PLAY

        KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_STOP,
        -> Command.PAUSE

        else -> null
    }
}
