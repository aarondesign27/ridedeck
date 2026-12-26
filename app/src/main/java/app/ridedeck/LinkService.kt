package app.ridedeck

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Runs on the pocket phone. Waits for the display to connect over Bluetooth, then:
 *  - tells it what music is playing and carries out play / pause / skip / volume,
 *  - fetches map tiles, routes and search results from the internet on its behalf.
 */
class LinkService : Service() {

    companion object {
        @Volatile var running = false
        @Volatile var status = "Stopped"
        @Volatile var mediaAccess = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(6)
    @Volatile private var alive = false
    @Volatile private var server: BluetoothServerSocket? = null
    @Volatile private var link: Link? = null

    private var controller: MediaController? = null
    private var sessionsHooked = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("link", "Bike display link", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, PhoneActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(this, "link")
            .setContentTitle("RideDeck")
            .setContentText("Sharing music controls and maps with your bike display")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(1, note)
        } catch (e: Exception) {
            status = "Could not start: ${e.message}"
            stopSelf()
            return
        }
        alive = true
        running = true
        thread(name = "link-server", isDaemon = true) { serve() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        alive = false
        running = false
        status = "Stopped"
        try { server?.close() } catch (e: Exception) {}
        link?.close()
        main.post { unhookMedia() }
        pool.shutdownNow()
        super.onDestroy()
    }

    // ---------------- Bluetooth ----------------

    private fun serve() {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        while (alive) {
            try {
                if (adapter == null || !adapter.isEnabled) {
                    status = "Bluetooth is off"
                    Thread.sleep(3000)
                    continue
                }
                status = "Waiting for the display"
                val ss = adapter.listenUsingRfcommWithServiceRecord("RideDeck", Link.SERVICE_UUID)
                server = ss
                val socket = ss.accept()
                ss.close()
                server = null
                val done = CountDownLatch(1)
                val l = Link(socket.inputStream, socket.outputStream, object : Link.Listener {
                    override fun onJson(text: String) = onMessage(text)
                    override fun onHttpRequest(id: Int, url: String) = onFetch(id, url)
                    override fun onClosed() { done.countDown() }
                })
                link = l
                l.start()
                status = "Connected to " + (try { socket.remoteDevice.name } catch (e: SecurityException) { null } ?: "display")
                main.post { hookMedia(); pushMedia(); pushStatus() }
                done.await()
                link = null
                try { socket.close() } catch (e: Exception) {}
            } catch (e: SecurityException) {
                status = "Bluetooth permission missing"
                sleepQuietly(3000)
            } catch (e: Exception) {
                if (alive) sleepQuietly(2000)
            }
        }
    }

    private fun sleepQuietly(ms: Long) { try { Thread.sleep(ms) } catch (e: InterruptedException) {} }

    private fun onFetch(id: Int, url: String) {
        val l = link ?: return
        try {
            pool.execute {
                val resp = try { Fetcher.fetch(url) } catch (e: Exception) { HttpResp(502, false, "text/plain", ByteArray(0)) }
                l.sendResponse(id, resp)
            }
        } catch (e: Exception) {
            // pool already shut down
        }
    }

    private fun onMessage(text: String) {
        val m = try { JSONObject(text) } catch (e: Exception) { return }
        main.post {
            when (m.optString("t")) {
                "hello" -> { hookMedia(); pushMedia(); pushStatus() }
                "ping" -> pushStatus()
                "media" -> mediaCommand(m.optString("cmd"))
            }
        }
    }

    private fun pushStatus() {
        val battery = getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        link?.sendJson(JSONObject().put("t", "status").put("battery", battery).put("mediaAccess", mediaAccess).toString())
    }

    // ---------------- music ----------------

    private val listenerName by lazy { ComponentName(this, MediaListener::class.java) }
    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list -> pickController(list ?: emptyList()) }
    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = pushMedia()
        override fun onPlaybackStateChanged(state: PlaybackState?) = pushMedia()
        override fun onSessionDestroyed() { setController(null); refreshSessions() }
    }

    /** Needs notification access; quietly does nothing until the user grants it. */
    private fun hookMedia() {
        val msm = getSystemService(MediaSessionManager::class.java)
        try {
            if (!sessionsHooked) {
                msm.addOnActiveSessionsChangedListener(sessionsListener, listenerName, main)
                sessionsHooked = true
            }
            mediaAccess = true
            pickController(msm.getActiveSessions(listenerName))
        } catch (e: SecurityException) {
            mediaAccess = false
        }
    }

    private fun refreshSessions() {
        try { pickController(getSystemService(MediaSessionManager::class.java).getActiveSessions(listenerName)) } catch (e: SecurityException) {}
    }

    private fun unhookMedia() {
        if (sessionsHooked) {
            getSystemService(MediaSessionManager::class.java).removeOnActiveSessionsChangedListener(sessionsListener)
            sessionsHooked = false
        }
        setController(null)
    }

    private fun pickController(list: List<MediaController>) {
        val playing = list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
        val keep = controller?.let { cur -> list.firstOrNull { it.sessionToken == cur.sessionToken } }
        setController(playing ?: keep ?: list.firstOrNull())
        pushMedia()
    }

    private fun setController(c: MediaController?) {
        if (c?.sessionToken == controller?.sessionToken) return
        controller?.unregisterCallback(controllerCallback)
        controller = c
        c?.registerCallback(controllerCallback, main)
    }

    private fun pushMedia() {
        val l = link ?: return
        val c = controller
        val md = c?.metadata
        val st = c?.playbackState
        val playing = st?.state == PlaybackState.STATE_PLAYING
        var position = st?.position ?: 0L
        if (st != null && playing) position += ((SystemClock.elapsedRealtime() - st.lastPositionUpdateTime) * st.playbackSpeed).toLong()
        val app = c?.let { try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(it.packageName, 0)).toString() } catch (e: Exception) { "" } } ?: ""
        l.sendJson(
            JSONObject()
                .put("t", "media")
                .put("title", md?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "")
                .put("artist", md?.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST) ?: "")
                .put("duration", maxOf(0L, md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L))
                .put("position", maxOf(0L, position))
                .put("playing", playing)
                .put("app", app)
                .toString()
        )
    }

    private fun mediaCommand(cmd: String) {
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (controller == null) hookMedia()
        val tc = controller?.transportControls
        when (cmd) {
            "toggle" -> when {
                tc == null -> mediaKey(audio, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) // wakes the last used player
                controller?.playbackState?.state == PlaybackState.STATE_PLAYING -> tc.pause()
                else -> tc.play()
            }
            "next" -> tc?.skipToNext() ?: mediaKey(audio, KeyEvent.KEYCODE_MEDIA_NEXT)
            "prev" -> tc?.skipToPrevious() ?: mediaKey(audio, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            "volup" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
            "voldown" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
        }
    }

    private fun mediaKey(audio: AudioManager, code: Int) {
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }
}
