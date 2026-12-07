package icu.kairo.link

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import icu.kairo.link.core.rover.GrantEnd
import icu.kairo.link.core.rover.GrantMode
import icu.kairo.link.core.rover.GrantState
import icu.kairo.link.core.rover.MoveRunner
import icu.kairo.link.core.rover.PilotArbiter
import icu.kairo.link.core.rover.RoverStatus

/**
 * Owns the Bluetooth link to Kairo's rover, its one camera stream and Blaine's grant, so a
 * timed window can keep relaying Kairo's moves with the screen off. The drive screen binds
 * here. Without a window the link lives only while the drive screen is open, as before.
 */
class RoverLinkService : Service(), RoverEngine.Listener {
    companion object {
        private const val CHANNEL = "rover"
        private const val NOTIFICATION_ID = 7
        const val ACTION_STOP = "icu.kairo.link.rover.STOP"
        const val ACTION_END = "icu.kairo.link.rover.END"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, RoverLinkService::class.java))
        }
    }

    inner class LocalBinder : Binder() { val service: RoverLinkService get() = this@RoverLinkService }

    private val binder = LocalBinder()
    val main = Handler(Looper.getMainLooper())
    val frames = RoverFrames()
    val grant = GrantState(now = { SystemClock.elapsedRealtime() })
    val runner = MoveRunner { SystemClock.elapsedRealtime() }
    val arbiter = PilotArbiter(grant, runner)
    var engine: RoverEngine? = null; private set
    var lastStatus: RoverStatus? = null; private set
    var lastState: String = ""; private set
    var lightSupported = false; private set
    var linked = false; private set
    private val listeners = LinkedHashSet<RoverEngine.Listener>()

    /** Told about every grant change (start, end) on the main thread; Task 7's relay and the UI listen. */
    val grantListeners = LinkedHashSet<() -> Unit>()

    lateinit var relay: PilotRelay; private set
    /** True while the drive screen is open; the main screen also binds but does not keep the link alive. */
    @Volatile private var driveScreenOpen = false

    fun attachDriveScreen() { driveScreenOpen = true }
    fun detachDriveScreen() { driveScreenOpen = false; if (!grant.active) closeLinkIfIdle() }

    override fun onBind(intent: Intent?): IBinder = binder
    override fun onUnbind(intent: Intent?): Boolean = true

    override fun onCreate() {
        super.onCreate()
        relay = PilotRelay(this, Prefs(this))
        grantListeners.add { relay.onGrantChanged() }
        onMoveCut = relay::onMoveCut
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Kairo's rover", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        when (intent?.action) {
            ACTION_STOP -> { blaineInput(GrantEnd.STOP_PRESSED); engine?.stop() }
            ACTION_END -> endGrant(GrantEnd.END_NOW)
        }
        return START_NOT_STICKY // never revive a rover link on its own
    }

    override fun onDestroy() {
        main.removeCallbacks(watchdog)
        endGrant(GrantEnd.LEFT_SCREEN)
        relay.close()
        engine?.stop(); engine?.close(); engine = null
        frames.close() // any pending frame request resolves into a closed relay, which ignores it
        super.onDestroy()
    }

    fun addListener(l: RoverEngine.Listener) {
        listeners.add(l)
        if (lastState.isNotEmpty()) l.onState(lastState)
        l.onLightSupported(lightSupported)
        lastStatus?.let(l::onStatus)
    }

    fun removeListener(l: RoverEngine.Listener) { listeners.remove(l) }

    fun connect(code: String) {
        if (engine == null) engine = RoverEngine(this, code, this)
        engine?.connect()
    }

    /** A new pairing code: end any handover and drop the link (the drive screen reconnects). */
    fun resetLink() {
        endGrant(GrantEnd.LEFT_SCREEN)
        engine?.stop(); engine?.close(); engine = null
        linked = false
        frames.setUrl(null)
    }

    /** Drop the link unless a window grant still needs it; then this service ends. */
    fun closeLinkIfIdle() {
        if (grant.active && grant.mode == GrantMode.WINDOW) return
        engine?.stop(); engine?.close(); engine = null
        linked = false
        frames.setUrl(null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Blaine hands the rover to Kairo: supervised (null) or a timed window of 15/30/60 minutes. */
    fun startGrant(windowMinutes: Int?) {
        if (grant.active) grant.end(GrantEnd.TOGGLE_OFF).also { sync() }
        if (windowMinutes == null) grant.startSupervised() else grant.startWindow(windowMinutes)
        sync()
    }

    /** Pad or STOP from Blaine takes the rover back; any move of Kairo's ends now. */
    fun blaineInput(reason: GrantEnd) {
        if (!grant.active && !runner.running) return
        val cut = arbiter.onBlaineInput(reason)
        if (cut != null) engine?.release()
        cut?.let { onMoveCut(it) }
        sync()
    }

    fun endGrant(reason: GrantEnd) {
        grant.end(reason)
        sync()
    }

    /** Set by the relay to report a move Kairo started that was cut short. */
    var onMoveCut: (PilotArbiter.Cut) -> Unit = {}

    private var wasActive = false
    private var shownMinutes = -1

    /**
     * Every grant change funnels here (and a 1 s watchdog, since a window or a Bluetooth gap
     * ends by time alone): an ended grant cuts Kairo's move and stops the rover, once.
     */
    private fun sync() {
        val active = grant.active
        if (wasActive && !active) {
            val cut = arbiter.onGrantEnded()
            if (cut != null) engine?.stop()
            cut?.let { onMoveCut(it) }
        }
        val minutes = grant.secondsLeft?.let { (it + 59) / 60 } ?: -1
        if (wasActive != active || minutes != shownMinutes) {
            shownMinutes = minutes
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
        }
        if (wasActive != active) {
            wasActive = active
            grantListeners.toList().forEach { it() }
            if (active) main.post(watchdog)
            // A window that ends with no drive screen open takes the link with it.
            else if (!driveScreenOpen) main.post { if (!grant.active && !driveScreenOpen) closeLinkIfIdle() }
        }
    }

    private val watchdog = object : Runnable {
        override fun run() {
            sync()
            main.removeCallbacks(this)
            if (wasActive) main.postDelayed(this, 1_000)
        }
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, RoverActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val window = grant.active && grant.mode == GrantMode.WINDOW
        val text = when {
            window -> "Kairo has the rover — ${((grant.secondsLeft ?: 0) + 59) / 60} min left"
            grant.active -> "Kairo is driving — you're watching"
            linked -> "Connected"
            else -> "Bluetooth LE link"
        }
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_link)
            .setContentTitle("Kairo's rover")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
        if (window) {
            fun action(code: Int, label: String, act: String) = Notification.Action.Builder(null, label,
                PendingIntent.getService(this, code, Intent(this, RoverLinkService::class.java).setAction(act),
                    PendingIntent.FLAG_IMMUTABLE)).build()
            b.addAction(action(1, "STOP", ACTION_STOP)).addAction(action(2, "End now", ACTION_END))
        }
        return b.build()
    }

    // RoverEngine.Listener: fan out on the main thread, remembering the latest for late binders.
    override fun onState(state: String) { lastState = state; listeners.toList().forEach { it.onState(state) } }
    override fun onStatus(status: RoverStatus) { lastStatus = status; listeners.toList().forEach { it.onStatus(status) } }
    override fun onLiveView(url: String?) { frames.setUrl(url); listeners.toList().forEach { it.onLiveView(url) } }
    override fun onRejected() {
        endGrant(GrantEnd.BLE_LOST)
        engine?.close(); engine = null
        listeners.toList().forEach { it.onRejected() }
    }
    override fun onLightSupported(supported: Boolean) {
        lightSupported = supported; listeners.toList().forEach { it.onLightSupported(supported) }
    }
    override fun onLink(connected: Boolean) {
        linked = connected
        if (connected) grant.bleBack()
        else arbiter.onLinkLost()?.let { onMoveCut(it) }
        sync()
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification())
        listeners.toList().forEach { it.onLink(connected) }
    }
}
