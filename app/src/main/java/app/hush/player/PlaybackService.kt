package app.hush.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.common.util.BitmapLoader
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import java.util.concurrent.Executors

/**
 * Owns the players so music keeps going with the screen off / app closed.
 *
 * - Deck 1 (internally A) is the main player. Decks B and C are extra independent players that is created only when
 *   you first use it (looping, with its own volume).
 * - player.volume is a gain applied to THIS app's audio only (independent of phone volume).
 * - Volume / speed are saved so they survive restarts.
 * - Battery: hardware audio offload on Deck 1 when the screen is off, no wake-ups when idle.
 * - There is no INTERNET permission in the manifest, so this service cannot use data or Wi-Fi.
 */
class PlaybackService : MediaSessionService() {

    companion object {
        const val ACTION_SLEEP = "app.hush.player.SLEEP"
        const val EXTRA_MINUTES = "minutes"
        const val ACTION_HALT = "app.hush.player.HALT"
        const val ACTION_RESUME = "app.hush.player.RESUME"
        const val ID_B = "deckB"
        const val ID_C = "deckC"
    }

    private var sessionA: MediaSession? = null
    private val extra = HashMap<String, MediaSession>() // decks B and C, created on first use
    private var exoA: ExoPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val wantPlay = HashSet<String>() // decks that should start as soon as their saved queue is back
    private val prefs by lazy { getSharedPreferences("hush", MODE_PRIVATE) }

    private val sleepRunnable = Runnable {
        sessionA?.player?.pause()
        extra.values.forEach { it.player.pause() }
        prefs.edit().putLong("sleepEnd", 0L).apply()
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            setOffload(intent.action == Intent.ACTION_SCREEN_OFF)
        }
    }

    /** Gives the notification, lock screen and the phone's media widget the song's real cover. */
    private val artPool = MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor())
    private val artLoader = object : BitmapLoader {
        override fun supportsMimeType(mimeType: String) = true

        override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> =
            artPool.submit<Bitmap> { BitmapFactory.decodeByteArray(data, 0, data.size) ?: placeholder() }

        override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> =
            artPool.submit<Bitmap> { uri.host?.let { Library.art(this@PlaybackService, it) } ?: placeholder() }
    }

    // no cover anywhere: a small red-label disc instead of the system's grey block
    private fun placeholder(): Bitmap {
        val b = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.BLACK)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = 0xFFD71921.toInt()
        c.drawCircle(256f, 256f, 150f, p)
        p.color = Color.BLACK
        c.drawCircle(256f, 256f, 14f, p)
        return b
    }

    // ---- remembering each deck's queue, so nothing has to be rebuilt after the app was closed ----

    private fun players(): Map<String, Player> =
        HashMap<String, Player>().also { m ->
            exoA?.let { m["A"] = it }
            extra.forEach { (k, s) -> m[k] = s.player }
        }

    private fun saveQueue(key: String, p: Player) {
        prefs.edit().putString("q$key", (0 until p.mediaItemCount).joinToString(",") { p.getMediaItemAt(it).mediaId })
            .putInt("qi$key", p.currentMediaItemIndex).putLong("qp$key", p.currentPosition).apply()
    }

    private fun saveSpot(key: String, p: Player) {
        prefs.edit().putInt("qi$key", p.currentMediaItemIndex).putLong("qp$key", p.currentPosition).apply()
    }

    private fun persister(key: String, p: Player) = object : Player.Listener {
        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) = saveQueue(key, p)
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = saveSpot(key, p)
        override fun onIsPlayingChanged(isPlaying: Boolean) { if (!isPlaying) saveSpot(key, p) }
        override fun onShuffleModeEnabledChanged(on: Boolean) { prefs.edit().putBoolean("shuf$key", on).apply() }
        override fun onRepeatModeChanged(mode: Int) { prefs.edit().putInt("rep$key", mode).apply() }
    }

    /** Puts the saved queue back, paused (not prepared, so it costs no battery until you press play). */
    private fun restore(key: String, p: Player) {
        p.shuffleModeEnabled = prefs.getBoolean("shuf$key", false)
        p.repeatMode = prefs.getInt("rep$key", if (key == "A") Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ALL)
        val ids = (prefs.getString("q$key", "") ?: "").split(',').filter { it.isNotEmpty() }
        if (ids.isEmpty()) return
        val idx = prefs.getInt("qi$key", 0)
        val pos = prefs.getLong("qp$key", 0L)
        io.execute {
            val byId = try { Library.query(this).associateBy { it.mediaId } } catch (e: Exception) { return@execute }
            val kept = ids.mapNotNull { byId[it] }
            if (kept.isEmpty()) return@execute
            val at = ids.take(idx).count { byId.containsKey(it) }.coerceIn(0, kept.size - 1)
            val items = if (key == "A") kept else kept.map {
                val md = it.mediaMetadata
                it.buildUpon().setMediaMetadata(
                    md.buildUpon().setArtist("DECK $key · " + (md.extras?.getString("artist") ?: "")).build()
                ).build()
            }
            handler.post {
                if (p.mediaItemCount == 0) {
                    p.setMediaItems(items, at, pos)
                    if (wantPlay.remove(key)) {
                        p.prepare()
                        p.play()
                    }
                }
            }
        }
    }

    private fun resumeDeck(key: String) {
        val p = (if (key == "A") exoA else ensureDeck(key).player) ?: return
        if (p.mediaItemCount > 0) {
            p.prepare()
            p.play()
        } else wantPlay.add(key) // the restore already under way will start it
    }

    private val audioAttrs = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

    /** Lets the widget / headset buttons / Bluetooth resume your last song when nothing is loaded. */
    private val callbackA = object : MediaSession.Callback {
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            val future = SettableFuture.create<MediaSession.MediaItemsWithStartPosition>()
            io.execute {
                try {
                    val items: List<MediaItem> = Library.query(this@PlaybackService)
                    if (items.isEmpty()) {
                        future.setException(UnsupportedOperationException("No music"))
                    } else {
                        val last = prefs.getString("lastId", null)
                        var idx = items.indexOfFirst { it.mediaId == last }
                        val pos = if (idx >= 0) prefs.getLong("lastPos", 0L) else 0L
                        if (idx < 0) idx = (Math.random() * items.size).toInt()
                        future.set(MediaSession.MediaItemsWithStartPosition(items, idx, pos))
                    }
                } catch (e: Exception) {
                    future.setException(e)
                }
            }
            return future
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs.edit().putLong("sleepEnd", 0L).putBoolean("isPlaying", false).putBoolean("aliveB", false).putBoolean("aliveC", false)
            .putBoolean("isPlayingB", false).putBoolean("isPlayingC", false).apply()
        HushWidget.refresh(this)

        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(audioAttrs, /* handleAudioFocus = */ false) // mix with other apps
            .setHandleAudioBecomingNoisy(true) // pause if headphones get unplugged
            .setWakeMode(C.WAKE_MODE_LOCAL)    // keep CPU awake only while playing local files
            .experimentalSetDynamicSchedulingEnabled(true) // sleep between audio buffers when offloading
            .build()
        exoA = player

        // Battery: with the screen off, hand decoding to the phone's audio DSP (if it supports the
        // format) and let the CPU sleep. With the screen on, decode normally.
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        setOffload(!pm.isInteractive)
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        // Restore saved settings.
        player.volume = prefs.getFloat("volume", 1f)
        player.playbackParameters = PlaybackParameters(prefs.getFloat("speed", 1f), 1f)
        player.addListener(object : Player.Listener {
            override fun onVolumeChanged(volume: Float) {
                prefs.edit().putFloat("volume", volume).apply()
            }

            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                prefs.edit().putFloat("speed", playbackParameters.speed).apply()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (mediaItem != null) {
                    prefs.edit().putString("lastId", mediaItem.mediaId)
                        .putBoolean("lossless", mediaItem.mediaMetadata.extras?.getBoolean("lossless") ?: false).apply()
                    HushWidget.refresh(this@PlaybackService)
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                val e = prefs.edit().putBoolean("isPlaying", isPlaying)
                if (!isPlaying) e.putLong("lastPos", player.currentPosition)
                e.apply()
                HushWidget.refresh(this@PlaybackService)
            }
        })

        player.addListener(persister("A", player))
        restore("A", player)
        sessionA = MediaSession.Builder(this, player).setCallback(callbackA).setBitmapLoader(artLoader).build()

        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this)
                .setNotificationIdProvider { s -> when (s.id) { ID_B -> 1002; ID_C -> 1003; else -> 1001 } }
                .build()
                .apply { setSmallIcon(R.drawable.ic_notif) }
        )
    }

    private fun setOffload(enabled: Boolean) {
        val p = exoA ?: return
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setAudioOffloadPreferences(
                TrackSelectionParameters.AudioOffloadPreferences.Builder()
                    .setAudioOffloadMode(
                        if (enabled) TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
                        else TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
                    )
                    .setIsSpeedChangeSupportRequired(true)
                    .build()
            )
            .build()
    }

    /** Decks B and C: created the first time the app connects to them. Own queue, volume and notification. */
    private fun ensureDeck(key: String): MediaSession {
        extra[key]?.let { return it }
        val p = ExoPlayer.Builder(this)
            .setAudioAttributes(audioAttrs, false)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        p.repeatMode = Player.REPEAT_MODE_ALL
        p.addListener(persister(key, p))
        restore(key, p)
        p.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                prefs.edit().putBoolean("isPlaying$key", isPlaying).apply()
                HushWidget.refresh(this@PlaybackService)
            }
        })
        prefs.edit().putBoolean("alive$key", true).apply()
        return MediaSession.Builder(this, p).setId("deck$key").setBitmapLoader(artLoader).build().also { extra[key] = it }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        when (val k = controllerInfo.connectionHints.getString("deck")) {
            "B", "C" -> ensureDeck(k)
            else -> sessionA
        }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SLEEP) {
            val minutes = intent.getIntExtra(EXTRA_MINUTES, 0)
            handler.removeCallbacks(sleepRunnable)
            if (minutes > 0) handler.postDelayed(sleepRunnable, minutes * 60_000L)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_HALT) {
            // everything stops, spots are saved, and the service shuts down completely
            players().forEach { (k, p) ->
                p.pause()
                saveSpot(k, p)
            }
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RESUME) {
            (intent.getStringExtra("keys") ?: "").forEach { resumeDeck(it.toString()) }
            return START_NOT_STICKY
        }
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away keeps music playing; if nothing is playing, shut down.
        val busy = (listOfNotNull(sessionA?.player) + extra.values.map { it.player })
            .any { it.playWhenReady && it.mediaItemCount > 0 }
        if (!busy) stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(sleepRunnable)
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: IllegalArgumentException) {
        }
        prefs.edit().putBoolean("isPlaying", false).putBoolean("aliveB", false).putBoolean("aliveC", false)
            .putBoolean("isPlayingB", false).putBoolean("isPlayingC", false).apply()
        HushWidget.refresh(this)
        players().forEach { (k, p) -> saveSpot(k, p) }
        sessionA?.run {
            player.release()
            release()
        }
        extra.values.forEach {
            it.player.release()
            it.release()
        }
        extra.clear()
        sessionA = null
        exoA = null
        io.shutdown()
        artPool.shutdown()
        super.onDestroy()
    }
}
