package icu.kairo.link

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import icu.kairo.link.core.PairingCode
import icu.kairo.link.core.rover.GrantEnd
import icu.kairo.link.core.rover.GrantMode
import icu.kairo.link.core.rover.RoverStatus
import icu.kairo.link.core.rover.StopReason
import icu.kairo.link.record.CameraFeed
import icu.kairo.link.record.GlCompositor
import icu.kairo.link.record.StackRecorder
import kotlin.math.roundToInt

/**
 * Drives Kairo's rover by hand: hold the pad to move, lift to stop, big STOP.
 * The Bluetooth link lives in [RoverLinkService]. Leaving, backgrounding or losing focus
 * stops the rover and ends a supervised handover to Kairo; only a timed window Blaine gave
 * Kairo keeps the link (and Kairo's moves) going without this screen.
 * Leaving or backgrounding also stops and saves any recording; a brief focus loss
 * (notification shade, heads-up call) does not cut the video.
 *
 * Top half: the S22+ back camera, with a record button that saves the phone camera
 * stacked over the rover's own view. Bottom half: rover view, light, pad, STOP.
 */
class RoverActivity : Activity(), RoverEngine.Listener {
    private lateinit var prefs: Prefs
    private var link: RoverLinkService? = null
    private var bound = false
    private val engine: RoverEngine? get() = link?.engine
    private lateinit var state: TextView
    private lateinit var detail: TextView
    private lateinit var codeBox: LinearLayout
    private lateinit var codeInput: EditText
    private lateinit var video: ImageView
    private lateinit var speed: SeekBar
    private lateinit var viewfinder: TextureView
    private lateinit var notice: TextView
    private lateinit var recordButton: TextView
    private lateinit var lightButton: Button
    private lateinit var kairoButton: Button
    private lateinit var kairoBanner: TextView
    private lateinit var pad: FrameLayout
    private lateinit var kairoDot: View
    private val holdSink: (Pair<Int, Int>?) -> Unit = { h -> runOnUiThread { showKairoHold(h) } }
    private val grantSink: () -> Unit = { updateKairoUi() }
    private val activitySink: (String?) -> Unit = { text -> runOnUiThread { showKairoActivity(text) } }
    private val frameSink: (Bitmap) -> Unit = { bmp ->
        compositor?.pushRoverFrame(bmp)
        runOnUiThread { if (resumed) video.setImageBitmap(bmp) }
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val s = (binder as RoverLinkService.LocalBinder).service
            link = s
            s.attachDriveScreen()
            s.addListener(this@RoverActivity)
            s.frames.subscribe(frameSink)
            s.grantListeners.add(grantSink)
            s.relay.onActivity = activitySink
            s.relay.onHold = holdSink
            // Kairo may look through the phone only while Blaine has this screen open and its camera live.
            s.relay.phoneCamera = { cb -> val c = compositor; if (c == null || !resumed) false else { c.captureCamera(cb); true } }
            updateKairoUi()
            if (resumed) connectIfReady()
        }
        override fun onServiceDisconnected(name: ComponentName) { link = null }
    }

    @Volatile private var compositor: GlCompositor? = null
    private var camera: CameraFeed? = null
    private var viewSurface: Surface? = null
    private var recorder: StackRecorder? = null
    private var recordStartedAt = 0L
    private var resumed = false
    private var askedMedia = false
    private var micNoticeShown = false
    private var lightSupported = false
    private var lastStatus: RoverStatus? = null
    private val ui = Handler(Looper.getMainLooper())

    private val bg = Color.rgb(12, 14, 20)
    private val fg = Color.rgb(226, 232, 240)
    private val dim = Color.rgb(140, 150, 170)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        bound = bindService(Intent(this, RoverLinkService::class.java), connection, Context.BIND_AUTO_CREATE)
        startCamera()
    }

    private val windowGrant get() = link?.grant?.let { it.active && it.mode == GrantMode.WINDOW } == true

    override fun onPause() {
        // Leaving the screen stops the rover and ends a supervised handover; the link closes
        // too unless Blaine gave Kairo a timed window, which carries on in the background.
        link?.let { s ->
            if (!windowGrant) {
                s.endGrant(GrantEnd.LEFT_SCREEN)
                s.engine?.pause(); s.engine?.stop()
            }
            leaveScreen(s)
        }
        if (bound) unbindService(connection)
        bound = false; link = null
        resumed = false
        stopCamera() // also stops and saves any recording
        super.onPause()
    }

    private fun leaveScreen(s: RoverLinkService) {
        s.detachDriveScreen()
        s.grantListeners.remove(grantSink)
        s.relay.onActivity = {}
        s.relay.onHold = {}
        showKairoHold(null)
        s.relay.phoneCamera = null
        s.frames.unsubscribe(frameSink)
        s.removeListener(this)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) return run { engine?.resume() }
        if (windowGrant) return // Kairo is driving on Blaine's timed window; this screen isn't its supervision
        link?.endGrant(GrantEnd.LEFT_SCREEN)
        engine?.pause(); engine?.stop()
    }

    override fun onDestroy() {
        stopCamera()
        super.onDestroy()
    }

    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun connectIfReady() {
        val code = prefs.roverCode
        codeBox.visibility = if (code == null) View.VISIBLE else View.GONE
        if (code == null) return showState("Enter the rover's pairing code")
        // Camera and mic are asked once, together with Bluetooth and before the rover connects:
        // a permission dialog pauses this screen, and pausing drops the rover.
        val bluetooth = listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        val media = if (askedMedia) emptyList() else listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        val needed = (bluetooth + media).filterNot(::granted)
        if (needed.isNotEmpty()) {
            askedMedia = true
            return requestPermissions(needed.toTypedArray(), 2)
        }
        val s = link ?: return // onServiceConnected calls back
        RoverLinkService.start(this)
        s.connect(code)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (granted(Manifest.permission.BLUETOOTH_SCAN) && granted(Manifest.permission.BLUETOOTH_CONNECT)) connectIfReady()
        else showState("Bluetooth permission is needed to drive the rover")
        startCamera()
    }

    // RoverEngine.Listener (called on the main thread)
    override fun onState(state: String) = showState(state)

    override fun onRejected() {
        codeBox.visibility = View.VISIBLE
        detail.text = ""
    }

    override fun onStatus(status: RoverStatus) {
        lastStatus = status
        val stop = if (status.stopReason == StopReason.NONE) "" else "stopped: ${status.stopReason.name.lowercase().replace('_', ' ')}"
        detail.text = buildString {
            append(if (status.driving) "driving" else "still")
            if (stop.isNotEmpty()) append(" · ").append(stop)
            if (!status.motorsCommissioned) append(" · motors locked until commissioning")
            append(" · cap ${status.speedCap}%")
            append(" · deadman trips ${status.deadmanTrips}")
            append(if (status.wifi) " · Wi-Fi ${status.ipv4}" else " · no Wi-Fi")
            if (status.serverSession) append(" · Kairo online")
        }
        updateLightButton()
    }

    override fun onLink(connected: Boolean) = updateKairoUi()

    /** The toggle and banner show the grant the service holds, never just what was tapped. */
    private fun updateKairoUi() {
        if (!::kairoButton.isInitialized) return
        val g = link?.grant
        val active = g?.active == true
        kairoButton.text = when {
            active && g?.mode == GrantMode.WINDOW -> "Kairo has the rover · ${(g.secondsLeft ?: 0) / 60 + 1} min"
            active -> "Kairo is driving · tap to take back"
            else -> "Let Kairo drive"
        }
        (kairoButton.background as GradientDrawable).setColor(if (active) Color.rgb(80, 140, 230) else Color.rgb(40, 46, 62))
        kairoButton.alpha = if (link?.linked == true || active) 1f else 0.5f
        showKairoActivity(if (active) "Kairo is driving — touch the pad or STOP to take the rover back" else null)
    }

    /** Where Kairo's hold sits on the pad: the inverse of the pad's own mixing (left = y + x, right = y - x). */
    private fun showKairoHold(hold: Pair<Int, Int>?) {
        if (!::kairoDot.isInitialized) return
        if (hold == null || pad.width == 0) { kairoDot.visibility = View.GONE; return }
        val (l, r) = hold
        val x = ((l - r) / 200f).coerceIn(-1f, 1f)
        val y = ((l + r) / 200f).coerceIn(-1f, 1f)
        kairoDot.translationX = (x + 1) / 2 * pad.width - kairoDot.width / 2f
        kairoDot.translationY = (1 - y) / 2 * pad.height - kairoDot.height / 2f
        kairoDot.visibility = View.VISIBLE
    }

    private fun showKairoActivity(text: String?) {
        if (!::kairoBanner.isInitialized) return
        kairoBanner.visibility = if (text == null) View.GONE else View.VISIBLE
        kairoBanner.text = text ?: ""
    }

    private fun onKairoToggle() {
        val s = link ?: return
        when {
            s.grant.active -> s.endGrant(GrantEnd.TOGGLE_OFF)
            prefs.pilotToken == null -> showNotice("Set up the pilot credential first")
            !s.linked -> showNotice("Connect to the rover first")
            else -> s.startGrant(null)
        }
        updateKairoUi()
    }

    override fun onLightSupported(supported: Boolean) {
        lightSupported = supported
        updateLightButton()
    }

    /** The button shows what the rover reports, never just what was last tapped. */
    private fun updateLightButton() {
        val s = lastStatus
        val usable = lightSupported && s?.authenticated == true
        lightButton.isEnabled = usable
        lightButton.alpha = if (usable) 1f else 0.5f
        lightButton.text = when {
            !lightSupported && s != null -> "Update the rover to use the light"
            s?.lightOn == true -> "💡 Light on"
            else -> "Light off"
        }
        (lightButton.background as GradientDrawable).setColor(
            if (s?.lightOn == true) Color.rgb(230, 190, 60) else Color.rgb(40, 46, 62))
        lightButton.setTextColor(if (s?.lightOn == true) Color.BLACK else fg)
    }

    override fun onLiveView(url: String?) {
        if (url == null) video.setImageDrawable(null) // the service's RoverFrames follows the URL
    }

    // Phone camera and recording

    private fun startCamera() {
        if (!resumed || compositor != null) return
        val st = viewfinder.surfaceTexture ?: return // onSurfaceTextureAvailable calls back
        if (!granted(Manifest.permission.CAMERA)) {
            recordButton.visibility = View.GONE
            return showNotice("Camera permission is off — driving still works")
        }
        val cam = CameraFeed(this)
        if (!cam.available) {
            cam.close()
            recordButton.visibility = View.GONE
            return showNotice("No back camera found")
        }
        val surface = Surface(st)
        val comp = GlCompositor()
        camera = cam; viewSurface = surface; compositor = comp
        comp.setViewfinderSize(viewfinder.width, viewfinder.height)
        comp.setCameraSize(cam.sensorSize.width, cam.sensorSize.height)
        comp.start(surface) { cameraTexture ->
            if (camera === cam) cam.open(cameraTexture) { err -> runOnUiThread { showNotice(err) } }
        }
        recordButton.visibility = View.VISIBLE
        showNotice("")
        updateRecordUi()
    }

    private fun stopCamera() {
        recorder?.stop() // returns at once; detaches and saves on the recorder's thread
        recorder = null
        ui.removeCallbacks(recordTicker)
        camera?.close(); camera = null
        compositor?.release(); compositor = null
        viewSurface?.release(); viewSurface = null
        if (::recordButton.isInitialized) updateRecordUi()
    }

    /** Never blocks: the recorder sets up and finishes on its own thread (the main thread drives the rover). */
    private fun toggleRecording() {
        val current = recorder
        if (current?.active == true) { current.stop(); recorder = null; updateRecordUi(); return }
        val comp = compositor ?: return showNotice("Camera isn't ready yet")
        val withAudio = granted(Manifest.permission.RECORD_AUDIO)
        if (!withAudio && !micNoticeShown) { micNoticeShown = true; showNotice("Recording without sound (microphone permission is off)") }
        val rec = StackRecorder(this, comp, withAudio)
        rec.onStarted = {
            recordStartedAt = SystemClock.elapsedRealtime()
            ui.removeCallbacks(recordTicker); ui.post(recordTicker)
        }
        rec.onFinished = { _, message ->
            if (recorder === rec) recorder = null
            showNotice(message); updateRecordUi()
        }
        recorder = rec
        rec.start()
        updateRecordUi()
    }

    private val recordTicker = object : Runnable {
        override fun run() {
            updateRecordUi()
            if (recorder?.active == true) ui.postDelayed(this, 500)
        }
    }

    private fun updateRecordUi() {
        val rec = recorder
        val on = rec?.active == true
        recordButton.text = when {
            !on -> "● REC"
            rec?.started != true -> "■ starting…"
            else -> {
                val s = (SystemClock.elapsedRealtime() - recordStartedAt) / 1000
                "■ %d:%02d".format(s / 60, s % 60)
            }
        }
        (recordButton.background as GradientDrawable).setColor(if (on) Color.rgb(200, 40, 40) else Color.argb(170, 0, 0, 0))
    }

    private fun showNotice(s: String) { if (::notice.isInitialized) notice.text = s }

    private fun showState(s: String) { if (::state.isInitialized) state.text = s }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Top half: phone camera viewfinder, record button, notices.
        val top = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        viewfinder = TextureView(this).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = startCamera()
                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { compositor?.setViewfinderSize(w, h) }
                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean { stopCamera(); return true }
                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
            }
        }
        top.addView(viewfinder, FrameLayout.LayoutParams(-1, -1))
        notice = text("", 13f, Color.WHITE).apply {
            setShadowLayer(4f, 0f, 0f, Color.BLACK); setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        top.addView(notice, FrameLayout.LayoutParams(-1, -2, Gravity.TOP or Gravity.START))
        recordButton = TextView(this).apply {
            text = "● REC"; textSize = 18f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER; setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(Color.argb(170, 0, 0, 0)) }
            visibility = View.GONE
            setOnClickListener { toggleRecording() }
        }
        top.addView(recordButton, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(12), dp(12))
        })
        root.addView(top)

        // Bottom half: status, rover view + light, pad, speed, STOP.
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.15f)
            // The app draws edge to edge (targetSdk 36): keep STOP clear of the navigation bar.
            setOnApplyWindowInsetsListener { v, insets ->
                val nav = insets.getInsets(android.view.WindowInsets.Type.systemBars()).bottom
                v.setPadding(dp(12), dp(8), dp(12), dp(12) + nav); insets
            }
        }
        state = text("", 14f, fg, bold = true).also(bottom::addView)
        detail = text("", 11f, dim, mono = true).apply { maxLines = 2 }.also(bottom::addView)

        codeBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        codeInput = EditText(this).apply {
            hint = "XXXX-XXXX-XXXX-XXXX"; setTextColor(fg); setHintTextColor(dim); typeface = Typeface.MONOSPACE; textSize = 20f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        codeBox.addView(text("Rover pairing code", 12f, dim, bold = true))
        codeBox.addView(codeInput)
        codeBox.addView(Button(this).apply {
            text = "Save code"; isAllCaps = false
            setOnClickListener {
                val n = PairingCode.normalize(codeInput.text.toString())
                if (n == null) showState("That pairing code isn't valid") else {
                    prefs.roverCode = PairingCode.format(n)
                    getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(codeInput.windowToken, 0)
                    codeInput.clearFocus()
                    link?.resetLink()
                    connectIfReady()
                }
            }
        })
        bottom.addView(codeBox)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(96)).apply { topMargin = dp(6) }
        }
        video = ImageView(this).apply {
            setBackgroundColor(Color.BLACK); scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.42f)
        }
        row.addView(video)
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.58f).apply { leftMargin = dp(10) }
        }
        lightButton = Button(this).apply {
            text = "Light off"; isAllCaps = false; textSize = 15f; isEnabled = false; alpha = 0.5f
            background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(Color.rgb(40, 46, 62)) }
            setTextColor(fg)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            setOnClickListener { engine?.setLight(lastStatus?.lightOn != true) } // the light doesn't take the rover back
        }
        controls.addView(lightButton)
        kairoButton = Button(this).apply {
            text = "Let Kairo drive"; isAllCaps = false; textSize = 14f
            background = GradientDrawable().apply { cornerRadius = dp(14).toFloat(); setColor(Color.rgb(40, 46, 62)) }
            setTextColor(fg)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(6) }
            setOnClickListener { onKairoToggle() }
        }
        controls.addView(kairoButton)
        row.addView(controls)
        bottom.addView(row)
        kairoBanner = text("", 13f, Color.rgb(150, 200, 255), bold = true).apply {
            visibility = View.GONE; setPadding(0, dp(6), 0, 0)
        }
        bottom.addView(kairoBanner)

        pad = FrameLayout(this).apply {
            background = GradientDrawable().apply { setColor(Color.rgb(28, 32, 44)); cornerRadius = dp(18).toFloat() }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) }
            addView(text("Hold to drive · lift to stop", 13f, dim).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(-1, -1))
        }
        kairoDot = View(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.rgb(80, 140, 230)) }
        }
        pad.addView(kairoDot, FrameLayout.LayoutParams(dp(44), dp(44)))
        pad.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val x = ((e.x / v.width) * 2 - 1).coerceIn(-1f, 1f)
                    val y = (1 - (e.y / v.height) * 2).coerceIn(-1f, 1f) // up = forward
                    val scale = speed.progress + 10
                    val left = ((y + x).coerceIn(-1f, 1f) * scale).roundToInt()
                    val right = ((y - x).coerceIn(-1f, 1f) * scale).roundToInt()
                    link?.blaineInput(GrantEnd.PAD_TOUCH) // Blaine's hand always wins: Kairo stops driving
                    engine?.hold(left, right)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> engine?.release()
            }
            true
        }
        bottom.addView(pad)

        val speedRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, 0)
        }
        speedRow.addView(text("Speed", 12f, dim, bold = true))
        speed = SeekBar(this).apply {
            max = 90; progress = 40 // 10..100 %
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        speedRow.addView(speed)
        speedRow.addView(TextView(this).apply {
            text = "Change code"; textSize = 12f; setTextColor(dim)
            setOnClickListener {
                link?.resetLink()
                codeInput.setText("")
                codeBox.visibility = View.VISIBLE
                detail.text = ""
                showState("Enter the rover's pairing code")
            }
        })
        bottom.addView(speedRow)

        bottom.addView(Button(this).apply {
            text = "STOP"; textSize = 26f; setTextColor(Color.WHITE); isAllCaps = false
            background = GradientDrawable().apply { setColor(Color.rgb(200, 40, 40)); cornerRadius = dp(14).toFloat() }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(84)).apply { topMargin = dp(8) }
            setOnClickListener { link?.blaineInput(GrantEnd.STOP_PRESSED); engine?.stop() }
        })
        root.addView(bottom)

        setContentView(root.apply { setBackgroundColor(bg) })
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun text(s: String, size: Float, color: Int, bold: Boolean = false, mono: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        typeface = when { mono -> Typeface.MONOSPACE; bold -> Typeface.DEFAULT_BOLD; else -> Typeface.DEFAULT }
    }
}
