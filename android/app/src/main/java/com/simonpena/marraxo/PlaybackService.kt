package com.simonpena.marraxo

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.MediaRouter2
import android.media.RouteDiscoveryPreference
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.simonpena.marraxo.upnp.MediaServer
import com.simonpena.marraxo.upnp.Renderer
import com.simonpena.marraxo.upnp.RendererPlayer
import com.simonpena.marraxo.upnp.OutputRoutes
import com.simonpena.marraxo.upnp.UpnpRouteProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns the player. Runs independently of the UI, so closing screens, locking
 * the phone or pressing Home never stops playback. Media3 provides the
 * notification and lock-screen controls from the session.
 *
 * Playback goes to this phone (ExoPlayer) or to a speaker or the TV
 * ([RendererPlayer]); [SET_OUTPUT] switches between them, keeping the queue
 * and position.
 */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private var recorder: PlayRecorder? = null
    private lateinit var queue: QueueStore
    private lateinit var radio: RadioQueue
    private val trackErrors = TrackErrors { title -> say(getString(R.string.cant_play, title)) }
    private val scope = MainScope()
    private lateinit var phone: ExoPlayer
    private var server: MediaServer? = null
    // Asks for the speakers and TV as routes, so the output switcher lists them for this app.
    private val routes = object : MediaRouter2.RouteCallback() {}

    override fun onCreate() {
        super.onCreate()
        setMediaNotificationProvider(notificationProvider(this))
        phone = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true) // pause when headphones are unplugged
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        recorder = PlayRecorder(PlayHistory(this), phone).also(phone::addListener)
        queue = QueueStore(this).also { it.restore(phone); it.follow(phone) }
        radio = RadioQueue(scope) { reasonText(resources, it) }.also { it.follow(phone) }
        trackErrors.follow(phone)
        // Tapping the notification (or the lock-screen controls) opens the app.
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, phone)
            .setSessionActivity(openApp)
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                ): MediaSession.ConnectionResult {
                    val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                        .add(SessionCommand(SET_OUTPUT, Bundle.EMPTY))
                        .add(SessionCommand(START_RADIO, Bundle.EMPTY))
                        .build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(commands)
                        .build()
                }

                override fun onCustomCommand(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand,
                    args: Bundle,
                ): ListenableFuture<SessionResult> {
                    when (customCommand.customAction) {
                        SET_OUTPUT -> setOutput(if (args.isEmpty) null else Renderer.fromBundle(args))
                        START_RADIO -> startRadio(args.getLong(EXTRA_SEED))
                        else -> return notSupported()
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }

                // Items from a controller arrive without their URI; restore it.
                override fun onAddMediaItems(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    mediaItems: MutableList<MediaItem>,
                ): ListenableFuture<MutableList<MediaItem>> = Futures.immediateFuture(
                    mediaItems.map { item ->
                        item.buildUpon()
                            .setUri(item.requestMetadata.mediaUri ?: item.localConfiguration?.uri)
                            .build()
                    }.toMutableList()
                )
            })
            .build()
        MediaRouter2.getInstance(this).registerRouteCallback(
            mainExecutor, routes, RouteDiscoveryPreference.Builder(listOf(UpnpRouteProvider.FEATURE), false).build(),
        )
        OutputRoutes.onPick = { setOutput(it) }
        OutputRoutes.onVolume = { v -> (session?.player as? RendererPlayer)?.setDeviceVolume(v, 0) }
    }

    private fun notSupported() = Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED))

    /**
     * Continues the radio the UI started with [seedId] already playing:
     * reads the library and liner notes away from the main thread, then
     * keeps three songs ahead. If the library can't be read (no permission),
     * the seed plays on its own.
     */
    private fun startRadio(seedId: Long) {
        val hidden = Hidden(this)
        val start = SystemClock.elapsedRealtime()
        scope.launch {
            val library = runCatching { hidden.filter(loadLibrary(this@PlaybackService)) }
                .onFailure { Log.w(TAG, "radio: can't read the library", it) }
                .getOrNull() ?: return@launch
            val links = withContext(Dispatchers.IO) {
                LinerNotes.open(LinerNotes.file(this@PlaybackService))?.use { it.links(library) }.orEmpty()
            }
            val seed = library.firstNotNullOfOrNull { a -> a.tracks.find { it.id == seedId } } ?: return@launch
            val built = Radio(library, RadioWeights.Radio, seed, links)
            Log.i(TAG, "radio from ${seed.title}, ${links.size} albums with notes, ready in ${SystemClock.elapsedRealtime() - start} ms")
            radio.start(built, seed)
        }
    }

    /** Moves the queue and position to [renderer], or back to this phone when null. */
    private fun setOutput(renderer: Renderer?, play: Boolean? = null) {
        val session = session ?: return
        val old = session.player
        if (old is RendererPlayer && old.renderer == renderer) return
        if (old === phone && renderer == null) return

        val new: Player = if (renderer == null) phone else {
            val server = server ?: MediaServer(this).also { server = it }
            RendererPlayer(this, renderer, server) { item ->
                item.mediaMetadata.extras?.getLong(EXTRA_ALBUM_ID)?.let { coverJpeg(this, it) }
            }.also {
                it.addListener(lost(renderer))
                it.addListener(object : Player.Listener {
                    override fun onDeviceVolumeChanged(volume: Int, muted: Boolean) { OutputRoutes.provider?.showVolume(volume) }
                })
            }
        }
        recorder?.attach(new, renderer?.name ?: "phone")
        queue.follow(new)
        radio.follow(new)
        trackErrors.follow(new)
        handOver(old, new, play ?: old.playWhenReady)
        session.player = new
        if (old is RendererPlayer) old.release()
        session.setSessionExtras(Bundle().apply { renderer?.let { putBundle(EXTRA_OUTPUT, it.toBundle()) } })
        showInOutputSwitcher(renderer)
    }

    /** The output switcher's chip follows a change made in the app. */
    private fun showInOutputSwitcher(renderer: Renderer?) {
        val provider = OutputRoutes.provider
        if (renderer == null) return provider?.releaseAll() ?: Unit
        if (provider?.isSelected(renderer) == true) return // picked in the switcher
        val router = MediaRouter2.getInstance(this)
        router.routes.find { UpnpRouteProvider.FEATURE in it.features && it.name == renderer.name }?.let(router::transferTo)
    }

    /** A renderer that stops answering: back to this phone, paused. */
    private fun lost(renderer: Renderer) = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            if (error.errorCode == PlaybackException.ERROR_CODE_REMOTE_ERROR) backToPhone("no answer: ${error.cause?.message}")
        }
    }

    private fun backToPhone(why: String) {
        val renderer = (session?.player as? RendererPlayer)?.renderer ?: return
        Log.w(TAG, "${renderer.name}: $why; back to the phone")
        setOutput(null, play = false)
        say(getString(R.string.output_lost, renderer.name))
    }

    private fun say(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = session?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        MediaRouter2.getInstance(this).unregisterRouteCallback(routes)
        OutputRoutes.onPick = null
        OutputRoutes.onVolume = null
        scope.cancel()
        queue.stop()
        recorder?.close()
        recorder = null
        session?.run {
            if (player !== phone) player.release()
            release()
        }
        phone.release()
        session = null
        server?.close()
        server = null
        super.onDestroy()
    }

    companion object {
        const val SET_OUTPUT = "com.simonpena.marraxo.SET_OUTPUT"
        const val EXTRA_OUTPUT = "output"
        private const val TAG = "PlaybackService"
        const val START_RADIO = "com.simonpena.marraxo.START_RADIO"
        const val EXTRA_SEED = "seed"
    }
}

/** Moves the queue, position, play state, shuffle and repeat from one player to another, and stops the first. */
/** Media3's playback notification, with the app's fin in the status bar. */
internal fun notificationProvider(context: Context) =
    DefaultMediaNotificationProvider.Builder(context).build().apply { setSmallIcon(R.drawable.ic_notification) }

internal fun handOver(from: Player, to: Player, play: Boolean = from.playWhenReady) {
    val items = List(from.mediaItemCount) { from.getMediaItemAt(it) }
    val index = from.currentMediaItemIndex
    val position = from.currentPosition
    from.stop()
    to.repeatMode = from.repeatMode
    if (items.isNotEmpty()) {
        to.setMediaItems(items, index, position)
        to.shuffleModeEnabled = from.shuffleModeEnabled // after the items: a speaker shuffles what it has
        to.prepare()
    }
    to.playWhenReady = play
}
