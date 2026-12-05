// Foreground media session. The Rust player is the source of position, and this service only mirrors it.
package io.github.techuouo520.folia

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PlaybackService : MediaSessionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mediaSession: MediaSession? = null
    private var player: FoliaPlayer? = null
    private var floatingLyrics: FloatingLyricsController? = null
    private val floatingReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                FloatingLyricsPermission.ACTION_UNLOCK -> floatingLyrics?.unlockFromNotification()
                FloatingLyricsPermission.ACTION_CLOSE -> floatingLyrics?.closeFromOverlay()
            }
        }
    }
    private val powerManager by lazy { getSystemService(Context.POWER_SERVICE) as android.os.PowerManager }
    private val wakeLock by lazy { powerManager
        .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK,"Folia:Playback").apply {setReferenceCounted(false)} }
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val lowPower = when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> true
                Intent.ACTION_SCREEN_ON -> false
                else -> return
            }
            FoliaApp.from(context).bridge.setLowPowerAudio(lowPower)
        }
    }
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                return
            }
            Log.i(TAG, "audio route disconnected, pausing")
            AudioFocus.clearResume()
            scope.launch {
                withContext(Dispatchers.IO) {runCatching {FoliaApp.from(context).bridge.pause()}.onFailure {Log.e(TAG,"pause after disconnect failed",it)}}
                AudioFocus.abandon();player?.refresh()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val app = FoliaApp.from(this)
        val created = FoliaPlayer(this, app.bridge, Looper.getMainLooper())
        val overlay = FloatingLyricsController(app).also {
            floatingLyrics = it
            app.floatingLyrics = it
            app.displaySettings.onFloatingLyricsChanged = { it.sync() }
        }
        created.onSnapshot = { snapshot ->
            val ongoing = snapshot.state == io.github.techuouo520.folia.bridge.TransportState.PLAYING ||
                (snapshot.loading && snapshot.state != io.github.techuouo520.folia.bridge.TransportState.PAUSED)
            if (ongoing && !wakeLock.isHeld) wakeLock.acquire()
            if (!ongoing && wakeLock.isHeld) wakeLock.release()
            overlay.onSnapshot(snapshot)
        }
        player = created
        setShowNotificationForIdlePlayer(SHOW_NOTIFICATION_FOR_IDLE_PLAYER_ALWAYS)
        val activity=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        mediaSession = MediaSession.Builder(this,created).setId("folia").setSessionActivity(activity)
            .setPeriodicPositionUpdateEnabled(true)
            .setCallback(object: MediaSession.Callback {
                override fun onPlaybackResumption(session: MediaSession,controller: MediaSession.ControllerInfo,isForPlayback: Boolean)=created.resumption()
            }).build()
        AudioFocus.onChanged = { created.refresh() }
        refresh = { created.refresh() }
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        val floatingFilter = IntentFilter().apply {
            addAction(FloatingLyricsPermission.ACTION_UNLOCK)
            addAction(FloatingLyricsPermission.ACTION_CLOSE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(noisy, filter, RECEIVER_NOT_EXPORTED)
            registerReceiver(screenReceiver, screenFilter, RECEIVER_NOT_EXPORTED)
            registerReceiver(floatingReceiver, floatingFilter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(noisy, filter)
            registerReceiver(screenReceiver, screenFilter)
            registerReceiver(floatingReceiver, floatingFilter)
        }
        FoliaApp.from(this).bridge.setLowPowerAudio(!powerManager.isInteractive)
        created.refresh()
        scope.launch {
            while(isActive) {
                created.refresh()
                delay(250)
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        floatingLyrics?.sync()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Match SalamPlayer: task dismissal pauses and checkpoints; ordinary backgrounding plays on.
        scope.launch {
            withContext(Dispatchers.IO) {runCatching {FoliaApp.from(this@PlaybackService).bridge.pause()}}
            AudioFocus.clearResume();AudioFocus.abandon();pauseAllPlayersAndStopSelf()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        if(wakeLock.isHeld) wakeLock.release()
        refresh = null
        AudioFocus.onChanged = null
        unregisterReceiver(noisy)
        unregisterReceiver(screenReceiver)
        unregisterReceiver(floatingReceiver)
        val app = FoliaApp.from(this)
        app.displaySettings.onFloatingLyricsChanged = null
        if (app.floatingLyrics === floatingLyrics) app.floatingLyrics = null
        floatingLyrics?.release()
        floatingLyrics = null
        app.bridge.setLowPowerAudio(false)
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        player = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "FoliaPlayback"
        private val main = Handler(Looper.getMainLooper())
        private var refresh: (() -> Unit)? = null

        fun requestRefresh() {
            val callback = refresh ?: return
            main.post(callback)
        }
    }
}
